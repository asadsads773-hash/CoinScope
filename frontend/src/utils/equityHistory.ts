import type {
  EquityChartPoint,
  EquityHistoryComparisonAnchor,
  EquityHistoryGap,
  EquityHistoryIdentityStatus,
  EquityHistoryPoint,
  EquityHistoryReport,
  TradingEnvironment,
} from '../types/equityHistory.ts'

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)
const isTradingEnvironment = (value: unknown): value is TradingEnvironment => (
  value === 'DEMO' || value === 'REAL'
)
const finite = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)
const count = (value: unknown): value is number => (
  typeof value === 'number' && Number.isInteger(value) && value >= 0
)
const instant = (value: unknown): value is string => (
  typeof value === 'string' && Number.isFinite(Date.parse(value))
)
const optionalInstant = (value: unknown): value is string | null => (
  value === null || instant(value)
)
const optionalNumber = (value: unknown): value is number | null => (
  value === null || finite(value)
)
const optionalText = (value: unknown): value is string | null => (
  value === null || typeof value === 'string'
)
const isIdentityStatus = (value: unknown): value is EquityHistoryIdentityStatus => (
  value === 'VERIFIED' || value === 'PENDING_VERIFICATION'
)
const DIGEST_PATTERN = /^(sha256:)?[0-9a-f]{64}$/

function isNull(value: unknown): value is null {
  return value === null
}

function validGap(value: unknown): value is EquityHistoryGap {
  return isRecord(value)
    && instant(value.from)
    && instant(value.to)
    && Date.parse(value.from) < Date.parse(value.to)
    && count(value.bucketCount)
    && value.bucketCount > 0
    && typeof value.reason === 'string'
    && value.reason.length > 0
}

/** A missing bucket carries no measurement at all; it must never look like zero. */
function validMissingPoint(value: UnknownRecord): boolean {
  return isNull(value.sampledAt)
    && isNull(value.sampledAtMs)
    && isNull(value.equity)
    && isNull(value.marginUsed)
    && isNull(value.marginSource)
    && isNull(value.flowFrom)
    && isNull(value.netExternalFlow)
    && isNull(value.externalFlowIn)
    && isNull(value.externalFlowOut)
    && isNull(value.flowBillCount)
    && isNull(value.flowDigest)
    && isNull(value.equityChangeSincePrevious)
    && isNull(value.transferAdjustedChangeSincePrevious)
    && isNull(value.comparisonFrom)
    && value.comparisonAnchorOutsideWindow === false
    && value.valuationComplete === false
    && value.marginComplete === false
    && value.flowComplete === false
    && value.complete === false
}

function validRecordedPoint(value: UnknownRecord): boolean {
  if (value.valuationComplete === true) {
    if (!finite(value.equity)) return false
  } else if (!isNull(value.equity)) return false
  if (value.marginComplete === true) {
    if (!finite(value.marginUsed)) return false
    if (!optionalText(value.marginSource)) return false
  } else {
    if (!isNull(value.marginUsed)) return false
    if (!isNull(value.marginSource)) return false
  }
  if (value.flowComplete === true) {
    if (!finite(value.netExternalFlow)) return false
    if (!finite(value.externalFlowIn)) return false
    if (!finite(value.externalFlowOut)) return false
    if (!count(value.flowBillCount)) return false
  } else {
    if (!isNull(value.netExternalFlow)) return false
    if (!isNull(value.externalFlowIn)) return false
    if (!isNull(value.externalFlowOut)) return false
    if (!isNull(value.flowBillCount)) return false
  }
  if (!instant(value.sampledAt) || !count(value.sampledAtMs)) return false
  if (!count(value.bucketStartMs) || !count(value.bucketEndMs)) return false
  if (value.sampledAtMs !== Date.parse(value.sampledAt)) return false
  if (value.sampledAtMs < value.bucketStartMs || value.sampledAtMs >= value.bucketEndMs) return false
  if (!optionalInstant(value.flowFrom)) return false
  if (!optionalText(value.flowDigest)) return false
  if (value.flowDigest !== null && !DIGEST_PATTERN.test(value.flowDigest)) return false
  if (!optionalNumber(value.equityChangeSincePrevious)) return false
  if (!optionalNumber(value.transferAdjustedChangeSincePrevious)) return false
  if (!optionalInstant(value.comparisonFrom)) return false
  if (typeof value.comparisonAnchorOutsideWindow !== 'boolean') return false
  return true
}

export function isEquityHistoryPoint(value: unknown): value is EquityHistoryPoint {
  if (!isRecord(value)) return false
  if (!instant(value.bucketStart)) return false
  if (!count(value.bucketStartMs) || value.bucketStartMs !== Date.parse(value.bucketStart)) return false
  if (!instant(value.bucketEnd) || !count(value.bucketEndMs)) return false
  if (value.bucketEndMs !== Date.parse(value.bucketEnd)) return false
  if (value.bucketEndMs <= value.bucketStartMs) return false
  if (typeof value.recorded !== 'boolean') return false
  if (typeof value.valuationComplete !== 'boolean') return false
  if (typeof value.marginComplete !== 'boolean') return false
  if (typeof value.flowComplete !== 'boolean') return false
  if (typeof value.complete !== 'boolean') return false
  if (!optionalText(value.reasonCode)) return false
  return value.recorded ? validRecordedPoint(value) : validMissingPoint(value)
}

function validComparisonAnchor(value: unknown): value is EquityHistoryComparisonAnchor {
  return isRecord(value)
    && instant(value.sampledAt)
    && count(value.sampledAtMs)
    && value.sampledAtMs === Date.parse(value.sampledAt)
    && instant(value.bucketStart)
    && count(value.bucketStartMs)
    && value.bucketStartMs === Date.parse(value.bucketStart)
    && value.outsideQueryWindow === true
    && optionalNumber(value.equity)
    && typeof value.complete === 'boolean'
}

function validOptionalComparisonAnchor(
  value: unknown,
): value is EquityHistoryComparisonAnchor | null {
  return value === null || validComparisonAnchor(value)
}

export function isEquityHistoryReport(
  data: unknown,
  environment: TradingEnvironment,
): data is EquityHistoryReport {
  if (!isRecord(data)
    || !isTradingEnvironment(environment)
    || data.scope !== 'ACCOUNT_EQUITY_HISTORY'
    || data.environment !== environment
    || data.currency !== 'USDT'
    || typeof data.enabled !== 'boolean'
    || typeof data.complete !== 'boolean'
    || typeof data.coverageComplete !== 'boolean'
    || !instant(data.from)
    || !instant(data.to)
    || Date.parse(data.from) >= Date.parse(data.to)
    || !instant(data.generatedAt)
    || !count(data.bucketSeconds)
    || data.bucketSeconds <= 0
    || !count(data.pointCount)
    || !count(data.recordedBucketCount)
    || !count(data.missingBucketCount)
    || !count(data.incompleteRecordCount)
    || !count(data.gapCount)
    || typeof data.message !== 'string'
    || !optionalText(data.accountId)
    || !isIdentityStatus(data.identityStatus)
    || typeof data.timeSemantics !== 'string'
    || data.timeSemantics.length === 0
    || !Array.isArray(data.points)
    || !data.points.every(isEquityHistoryPoint)
    || !Array.isArray(data.gaps)
    || !data.gaps.every(validGap)
    || !count(data.excludedSampleCount)
    || (data.outsideWindowAnchorCount !== 0 && data.outsideWindowAnchorCount !== 1)
    || !validOptionalComparisonAnchor(data.comparisonAnchor)) return false
  if ((data.accountId === null) !== (data.identityStatus === 'PENDING_VERIFICATION')) return false
  const comparisonAnchor = data.comparisonAnchor
  if (comparisonAnchor !== null && !validComparisonAnchor(comparisonAnchor)) return false
  if (data.outsideWindowAnchorCount === 0 && comparisonAnchor !== null) return false
  if (data.outsideWindowAnchorCount === 1 && comparisonAnchor === null) return false
  const fromMs = Date.parse(data.from)
  const toMs = Date.parse(data.to)
  const bucketStepMs = data.bucketSeconds * 1_000
  if (comparisonAnchor !== null) {
    if (comparisonAnchor.bucketStartMs % bucketStepMs !== 0) return false
    if (comparisonAnchor.sampledAtMs < comparisonAnchor.bucketStartMs
      || comparisonAnchor.sampledAtMs >= comparisonAnchor.bucketStartMs + bucketStepMs) return false
  }
  for (const point of data.points) {
    if (point.bucketEndMs - point.bucketStartMs !== bucketStepMs) return false
    if (point.bucketStartMs % bucketStepMs !== 0) return false
    if (point.comparisonAnchorOutsideWindow) {
      if (comparisonAnchor === null) return false
      if (point.comparisonFrom !== comparisonAnchor.sampledAt) return false
    }
    if (!point.recorded) continue
    if (point.sampledAtMs === null) return false
    if (point.sampledAtMs < fromMs || point.sampledAtMs > toMs) return false
    if (point.sampledAtMs < point.bucketStartMs || point.sampledAtMs >= point.bucketEndMs) return false
  }
  if (comparisonAnchor !== null
    && comparisonAnchor.sampledAtMs >= fromMs
    && comparisonAnchor.sampledAtMs <= toMs) return false
  const recorded = data.points.filter(point => point.recorded).length
  const missing = data.points.length - recorded
  const incomplete = data.points.filter(point => point.recorded && !point.complete).length
  if (data.pointCount !== data.points.length) return false
  if (data.recordedBucketCount !== recorded) return false
  // An account that has never been sampled reports the whole window as missing
  // without emitting per-bucket points; every other response must agree.
  const missingAgrees = data.missingBucketCount === missing
    || (data.points.length === 0 && data.missingBucketCount > 0)
  if (!missingAgrees) return false
  if (data.incompleteRecordCount !== incomplete) return false
  if (data.gapCount !== data.gaps.length) return false
  if (data.points.filter(point => point.comparisonAnchorOutsideWindow).length !== data.outsideWindowAnchorCount) return false
  if (data.identityStatus === 'PENDING_VERIFICATION' && recorded > 0) return false
  if (!data.enabled && (data.points.length > 0 || data.gaps.length > 0)) return false
  return true
}

export function normalizeEquityHistoryData(
  data: unknown,
  environment: TradingEnvironment,
): EquityHistoryReport {
  if (!isEquityHistoryReport(data, environment)) throw Error('权益曲线响应无效')
  return data
}

function responsePayload(response: unknown): unknown {
  return isRecord(response) ? response.data : undefined
}

export function normalizeEquityHistoryResponse(
  response: unknown,
  environment: TradingEnvironment,
): EquityHistoryReport {
  return normalizeEquityHistoryData(responsePayload(response), environment)
}

/** Chart series keep real nulls so ECharts breaks the line instead of drawing zero. */
export function equityChartSeries(points: EquityHistoryPoint[]): EquityChartPoint[] {
  return points.map(point => ({
    bucketStart: point.bucketStart,
    recorded: point.recorded,
    equity: point.equity,
    transferAdjustedChangeSincePrevious: point.transferAdjustedChangeSincePrevious,
  }))
}
