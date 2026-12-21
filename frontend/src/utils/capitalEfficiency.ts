import type {
  CapitalEfficiencyCoverage,
  CapitalEfficiencyDenominator,
  CapitalEfficiencyGap,
  CapitalEfficiencyNumerator,
  CapitalEfficiencyReport,
  CapitalEfficiencyResult,
  CapitalEfficiencySamples,
  TradingEnvironment,
} from '../types/capitalEfficiency.ts'

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)
const finite = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value)
const count = (value: unknown): value is number => (
  typeof value === 'number' && Number.isInteger(value) && value >= 0
)
const instant = (value: unknown): value is string => (
  typeof value === 'string' && Number.isFinite(Date.parse(value))
)
const optionalInstant = (value: unknown): value is string | null => value === null || instant(value)
const optionalText = (value: unknown): value is string | null => value === null || typeof value === 'string'
const optionalNumber = (value: unknown): value is number | null => value === null || finite(value)
const environment = (value: unknown): value is TradingEnvironment => value === 'DEMO' || value === 'REAL'
const digest = (value: unknown): value is string => (
  typeof value === 'string' && /^sha256:[0-9a-f]{64}$/.test(value)
)
const close = (left: number, right: number): boolean => (
  Math.abs(left - right) <= Math.max(1e-9, Math.max(Math.abs(left), Math.abs(right)) * 1e-10)
)

function responsePayload(response: unknown): unknown {
  return isRecord(response) ? response.data : undefined
}

function validGap(value: unknown): value is CapitalEfficiencyGap {
  return isRecord(value)
    && instant(value.from)
    && instant(value.to)
    && Date.parse(value.from) < Date.parse(value.to)
    && count(value.durationMilliseconds)
    && value.durationMilliseconds === Date.parse(value.to) - Date.parse(value.from)
    && typeof value.reason === 'string'
    && value.reason.length > 0
}

function validSegment(value: unknown): value is { from: string; to: string; durationMilliseconds: number } {
  return isRecord(value)
    && instant(value.from)
    && instant(value.to)
    && Date.parse(value.from) < Date.parse(value.to)
    && count(value.durationMilliseconds)
    && value.durationMilliseconds === Date.parse(value.to) - Date.parse(value.from)
}

function validCoverage(
  value: unknown,
  windowMilliseconds: number,
  fromMilliseconds: number,
  toMilliseconds: number,
): value is CapitalEfficiencyCoverage {
  if (!isRecord(value)
    || typeof value.complete !== 'boolean'
    || typeof value.coverageMilliseconds !== 'number'
    || !finite(value.coverageMilliseconds)
    || value.coverageMilliseconds < 0
    || value.coverageMilliseconds > windowMilliseconds
    || !finite(value.coverageSeconds)
    || !finite(value.coverageRatio)
    || !count(value.gapCount)
    || !Array.isArray(value.gaps)
    || !value.gaps.every(validGap)) return false
  if (!close(value.coverageSeconds, value.coverageMilliseconds / 1000)) return false
  if (!close(value.coverageRatio, value.coverageMilliseconds / windowMilliseconds)) return false
  if (value.gapCount !== value.gaps.length) return false
  if (value.complete !== (value.gaps.length === 0 && value.coverageMilliseconds === windowMilliseconds)) {
    return false
  }
  if (!value.gaps.every(gap => (
    Date.parse(gap.from) >= fromMilliseconds && Date.parse(gap.to) <= toMilliseconds
  ))) return false
  if (value.expiredMilliseconds !== undefined) {
    const expiredTotal = value.gaps.reduce((sum, gap) => sum + gap.durationMilliseconds, 0)
    if (!finite(value.expiredMilliseconds)
      || value.expiredMilliseconds < 0
      || value.expiredMilliseconds > windowMilliseconds
      || !close(value.expiredMilliseconds, expiredTotal)) return false
  }
  if (value.coveredSegments !== undefined) {
    if (!Array.isArray(value.coveredSegments) || !value.coveredSegments.every(validSegment)) return false
    if (!value.coveredSegments.every(segment => (
      Date.parse(segment.from) >= fromMilliseconds && Date.parse(segment.to) <= toMilliseconds
    ))) return false
    const coveredTotal = value.coveredSegments.reduce((sum, segment) => sum + segment.durationMilliseconds, 0)
    if (!close(coveredTotal, value.coverageMilliseconds)) return false
  }
  if (value.expiredSegments !== undefined) {
    if (!Array.isArray(value.expiredSegments) || !value.expiredSegments.every(validGap)) return false
    if (!value.expiredSegments.every(segment => (
      Date.parse(segment.from) >= fromMilliseconds && Date.parse(segment.to) <= toMilliseconds
    ))) return false
    if (value.expiredMilliseconds !== undefined) {
      const expiredTotal = value.expiredSegments.reduce((sum, segment) => sum + segment.durationMilliseconds, 0)
      if (!close(expiredTotal, value.expiredMilliseconds)) return false
    }
  }
  if (value.coveredSegments !== undefined && value.expiredSegments !== undefined
    && (value.coveredSegments.length > 0 || value.expiredSegments.length > 0)) {
    const partitions = [
      ...value.coveredSegments.map(segment => ({
        from: segment.from,
        to: segment.to,
      })),
      ...value.expiredSegments.map(segment => ({
        from: segment.from,
        to: segment.to,
      })),
    ].sort((left, right) => Date.parse(left.from) - Date.parse(right.from))
    const expiredTotal = value.expiredSegments.reduce((sum, segment) => sum + segment.durationMilliseconds, 0)
    if (value.coverageMilliseconds + expiredTotal !== windowMilliseconds) return false
    let cursor = fromMilliseconds
    for (const segment of partitions) {
      if (Date.parse(segment.from) !== cursor || Date.parse(segment.to) <= cursor) return false
      cursor = Date.parse(segment.to)
    }
    if (cursor !== toMilliseconds) return false
  }
  return true
}

function validSamples(value: unknown): value is CapitalEfficiencySamples {
  return isRecord(value)
    && count(value.inputCount)
    && count(value.uniqueCount)
    && count(value.validMarginCount)
    && count(value.duplicateIgnoredCount)
    && count(value.conflictingDuplicateCount)
    && count(value.validIntervalCount)
    && count(value.zeroMarginIntervalCount)
    && value.uniqueCount <= value.inputCount
    && value.validMarginCount <= value.uniqueCount
    && value.zeroMarginIntervalCount <= value.validIntervalCount
    && (value.outsideAnchorUsed === undefined || typeof value.outsideAnchorUsed === 'boolean')
}

function validWatermark(value: unknown, fromMilliseconds: number, toMilliseconds: number): boolean {
  if (!isRecord(value)
    || typeof value.syncStatus !== 'string'
    || value.syncStatus.length === 0
    || !optionalText(value.syncPhase)
    || typeof value.committed !== 'boolean'
    || typeof value.reused !== 'boolean'
    || typeof value.queryCovered !== 'boolean'
    || !optionalInstant(value.windowFrom)
    || !optionalInstant(value.windowTo)
    || !optionalInstant(value.coveredFrom)
    || !optionalInstant(value.coveredTo)
    || !optionalText(value.runId)
    || !optionalText(value.reasonCode)) return false
  const windowFrom = instant(value.windowFrom) ? value.windowFrom : null
  const windowTo = instant(value.windowTo) ? value.windowTo : null
  const coveredFrom = instant(value.coveredFrom) ? value.coveredFrom : null
  const coveredTo = instant(value.coveredTo) ? value.coveredTo : null
  if (windowFrom !== null && windowTo !== null
    && Date.parse(windowFrom) >= Date.parse(windowTo)) return false
  if (value.committed
    && (coveredFrom === null || coveredTo === null
      || Date.parse(coveredFrom) >= Date.parse(coveredTo))) return false
  const expectedQueryCovered = value.committed
    && coveredFrom !== null
    && coveredTo !== null
    && Date.parse(coveredFrom) <= fromMilliseconds
    && Date.parse(coveredTo) >= toMilliseconds
  if (value.queryCovered !== expectedQueryCovered) return false
  return !(value.reused && (!value.queryCovered || value.syncStatus !== 'RUNNING'))
}

function validDenominator(
  value: unknown,
  coverage: CapitalEfficiencyCoverage,
): value is CapitalEfficiencyDenominator {
  if (!isRecord(value)
    || typeof value.available !== 'boolean'
    || !optionalNumber(value.capitalTimeUsdtSeconds)
    || !optionalNumber(value.capitalTimeUsdtHours)
    || !optionalNumber(value.averageOccupiedUsdt)
    || typeof value.zeroMarginCovered !== 'boolean') return false
  if (coverage.coverageSeconds <= 0) {
    return value.available === false
      && value.capitalTimeUsdtSeconds === null
      && value.capitalTimeUsdtHours === null
      && value.averageOccupiedUsdt === null
      && value.zeroMarginCovered === false
  }
  if (!value.available
    || !finite(value.capitalTimeUsdtSeconds)
    || !finite(value.capitalTimeUsdtHours)
    || !finite(value.averageOccupiedUsdt)
    || value.capitalTimeUsdtSeconds < 0
    || value.capitalTimeUsdtHours < 0
    || value.averageOccupiedUsdt < 0) return false
  const expectedAverage = value.capitalTimeUsdtSeconds / coverage.coverageSeconds
  return close(value.averageOccupiedUsdt, expectedAverage)
    && close(value.capitalTimeUsdtHours, value.capitalTimeUsdtSeconds / 3600)
    && value.zeroMarginCovered === (value.averageOccupiedUsdt === 0)
}

function validNumerator(
  value: unknown,
  environmentValue: TradingEnvironment,
): value is CapitalEfficiencyNumerator {
  if (!isRecord(value)
    || !instant(value.from)
    || !instant(value.to)
    || value.environment !== environmentValue
    || !optionalText(value.accountId)
    || value.currency !== 'USDT'
    || typeof value.complete !== 'boolean'
    || !optionalText(value.reasonCode)
    || !count(value.billCount)
    || !count(value.tradeBillCount)
    || !count(value.fundingBillCount)
    || !count(value.transferBillCount)
    || !count(value.unclassifiedBillCount)
    || !optionalNumber(value.netRealizedPnl)
    || !optionalNumber(value.grossRealizedPnl)
    || !optionalNumber(value.tradingFees)
    || !optionalNumber(value.fundingPnl)
    || !optionalNumber(value.transferIn)
    || !optionalNumber(value.transferOut)
    || !optionalNumber(value.netExternalFlow)
    || (value.billSetDigest !== null && !digest(value.billSetDigest))) return false
  if (value.watermark !== undefined
    && !validWatermark(value.watermark, Date.parse(value.from), Date.parse(value.to))) return false
  if (!value.complete) {
    return value.netRealizedPnl === null
      && value.grossRealizedPnl === null
      && value.tradingFees === null
      && value.fundingPnl === null
      && value.transferIn === null
      && value.transferOut === null
      && value.netExternalFlow === null
      && value.billSetDigest === null
      && typeof value.reasonCode === 'string'
      && value.reasonCode.length > 0
  }
  if (!finite(value.netRealizedPnl)
    || !finite(value.grossRealizedPnl)
    || !finite(value.tradingFees)
    || !finite(value.fundingPnl)
    || !finite(value.transferIn)
    || !finite(value.transferOut)
    || !finite(value.netExternalFlow)
    || !digest(value.billSetDigest)) return false
  return close(value.netRealizedPnl, value.grossRealizedPnl + value.tradingFees + value.fundingPnl)
    && value.transferIn >= 0
    && value.transferOut <= 0
    && close(value.netExternalFlow, value.transferIn + value.transferOut)
    && value.billCount === value.tradeBillCount + value.fundingBillCount
    && value.unclassifiedBillCount === 0
}

function validEfficiency(
  value: unknown,
  report: {
    coverageComplete: boolean
    scopeAligned: boolean
    zeroDenominator: boolean
    numerator: CapitalEfficiencyNumerator
    denominator: CapitalEfficiencyDenominator
  },
): value is CapitalEfficiencyResult {
  if (!isRecord(value)
    || typeof value.available !== 'boolean'
    || typeof value.zeroDenominator !== 'boolean'
    || value.annualization !== 'NONE'
    || !optionalNumber(value.ratio)
    || !optionalNumber(value.percent)) return false
  if (!value.available) {
    return value.ratio === null
      && value.percent === null
      && (value.zeroDenominator === report.zeroDenominator)
  }
  if (!report.coverageComplete
    || !report.scopeAligned
    || !report.numerator.complete
    || !finite(report.numerator.netRealizedPnl)
    || !finite(report.denominator.averageOccupiedUsdt)
    || report.denominator.averageOccupiedUsdt <= 0) return false
  const expected = report.numerator.netRealizedPnl / report.denominator.averageOccupiedUsdt
  return finite(value.ratio)
    && finite(value.percent)
    && close(value.ratio, expected)
    && close(value.percent, expected * 100)
    && value.zeroDenominator === false
}

export function isCapitalEfficiencyReport(
  data: unknown,
  expectedEnvironment: TradingEnvironment,
): data is CapitalEfficiencyReport {
  if (!isRecord(data)
    || typeof data.enabled !== 'boolean'
    || data.scope !== 'ACCOUNT_CAPITAL_EFFICIENCY'
    || !environment(data.environment)
    || data.environment !== expectedEnvironment
    || data.currency !== 'USDT'
    || !optionalText(data.accountId)
    || !instant(data.from)
    || !instant(data.to)
    || Date.parse(data.from) >= Date.parse(data.to)
    || !optionalInstant(data.requestedFrom)
    || !instant(data.requestedTo)
    || !instant(data.generatedAt)
    || !finite(data.windowSeconds)
    || !count(data.bucketSeconds)
    || data.bucketSeconds <= 0
    || !count(data.maxGapSeconds)
    || data.maxGapSeconds <= 0
    || typeof data.coverageComplete !== 'boolean'
    || typeof data.scopeAligned !== 'boolean'
    || typeof data.complete !== 'boolean'
    || typeof data.efficiencyAvailable !== 'boolean'
    || typeof data.zeroDenominator !== 'boolean'
    || typeof data.zeroMarginCovered !== 'boolean'
    || typeof data.definition !== 'string'
    || typeof data.intervalRule !== 'string'
    || typeof data.formula !== 'string'
    || typeof data.efficiencyFormula !== 'string'
    || !Array.isArray(data.reasonCodes)
    || !data.reasonCodes.every(reason => typeof reason === 'string' && reason.length > 0)
    || typeof data.message !== 'string'
    || data.message.length === 0) return false
  const fromMilliseconds = Date.parse(data.from)
  const toMilliseconds = Date.parse(data.to)
  const windowMilliseconds = toMilliseconds - fromMilliseconds
  if (!close(data.windowSeconds, windowMilliseconds / 1000)) return false
  if (!validCoverage(data.coverage, windowMilliseconds, fromMilliseconds, toMilliseconds)) return false
  if (!validSamples(data.samples)) return false
  if (!validDenominator(data.denominator, data.coverage)) return false
  if (!validNumerator(data.numerator, expectedEnvironment)) return false
  if (!validEfficiency(data.efficiency, {
    coverageComplete: data.coverageComplete,
    scopeAligned: data.scopeAligned,
    zeroDenominator: data.zeroDenominator,
    numerator: data.numerator,
    denominator: data.denominator,
  })) return false
  if (data.numerator.from !== data.from || data.numerator.to !== data.to) return false
  if (data.numerator.accountId !== data.accountId) return false
  if (data.coverageComplete !== data.coverage.complete) return false
  if (!data.enabled && (data.accountId !== null
    || data.coverageComplete
    || data.scopeAligned
    || data.complete
    || data.efficiencyAvailable
    || data.samples.inputCount !== 0
    || data.coverage.coverageMilliseconds !== 0)) return false
  const aligned = data.coverageComplete
    && data.numerator.complete
    && data.numerator.from === data.from
    && data.numerator.to === data.to
    && data.numerator.accountId === data.accountId
    && data.numerator.currency === data.currency
    && data.numerator.environment === data.environment
  if (data.scopeAligned !== aligned) return false
  if (data.complete !== (data.enabled && data.scopeAligned)) return false
  if (data.zeroDenominator !== (data.denominator.averageOccupiedUsdt === 0)
    || data.zeroMarginCovered !== data.denominator.zeroMarginCovered) return false
  if (data.efficiencyAvailable !== data.efficiency.available) return false
  if (data.efficiencyAvailable !== (
    data.enabled
    && data.scopeAligned
    && finite(data.denominator.averageOccupiedUsdt)
    && data.denominator.averageOccupiedUsdt > 0
  )) return false
  if (!data.efficiencyAvailable && data.reasonCodes.length === 0) return false
  return true
}

export function normalizeCapitalEfficiencyData(
  data: unknown,
  expectedEnvironment: TradingEnvironment,
): CapitalEfficiencyReport {
  if (!isCapitalEfficiencyReport(data, expectedEnvironment)) {
    throw Error('资本使用效率响应无效')
  }
  return data
}

export function normalizeCapitalEfficiencyResponse(
  response: unknown,
  expectedEnvironment: TradingEnvironment,
): CapitalEfficiencyReport {
  return normalizeCapitalEfficiencyData(responsePayload(response), expectedEnvironment)
}
