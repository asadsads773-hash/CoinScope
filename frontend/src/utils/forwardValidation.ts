import type {
  ForwardBaseline,
  ForwardCurrentEvaluation,
  ForwardCurrentHealth,
  ForwardEligibleSession,
  ForwardExecutionKind,
  ForwardObservation,
  ForwardObservationStatus,
  ForwardRoundTrip,
  ForwardRunHealth,
  ForwardSealedLookup,
  ForwardSealedResult,
  ForwardValidationCriteria,
  ForwardValidationExcluded,
  ForwardValidationGap,
  ForwardValidationMetrics,
  ForwardValidationOverview,
  ForwardValidationSample,
  ForwardValidationStrategy,
  ForwardValidationTrade,
} from '../types/forwardValidation.ts'

type UnknownRecord = Record<string, unknown>

export interface ForwardValidationClient {
  get(path: string): Promise<{ data: unknown }>
  post(path: string, body?: unknown): Promise<{ data: unknown }>
}

export interface ForwardValidationPanelState {
  overview: ForwardValidationOverview | null
  selected: ForwardObservation | null
  sealedLookup: ForwardSealedLookup | null
  loading: boolean
  error: string
}

export interface ForwardValidationController {
  load(observationId?: string): Promise<void>
  select(observationId: string): Promise<void>
  freeze(payload: UnknownRecord): Promise<void>
  sample(observationId: string): Promise<void>
  lookupSealed(resultId: string): Promise<void>
  getState(): ForwardValidationPanelState
}

const STATUSES: ForwardObservationStatus[] = [
  'RUNNING_HEALTHY', 'OBSERVING', 'INSUFFICIENT_SAMPLE', 'PASSED', 'FAILED',
]
const HEALTH: ForwardRunHealth[] = ['HEALTHY', 'STALE', 'DEGRADED', 'STOPPED', 'UNKNOWN', 'NOT_STARTED']
const CURRENT_EVALUATIONS = [
  'PASSED', 'EVIDENCE_STALE', 'RUNNING_HEALTHY', 'OBSERVING', 'INSUFFICIENT_SAMPLE', 'FAILED',
]
const EXECUTIONS: ForwardExecutionKind[] = ['OPEN', 'CLOSE', 'PRESTART_CLOSE', 'REVERSE_OPEN']
const TRIP_STATUSES = ['OPEN', 'PARTIALLY_CLOSED', 'CLOSED']
const CONCLUSIONS = ['PASSED', 'FAILED', 'INSUFFICIENT_SAMPLE']

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)
const text = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0
const optionalText = (value: unknown): value is string | null => value === null || typeof value === 'string'
const finite = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value)
const count = (value: unknown): value is number => finite(value) && Number.isInteger(value) && value >= 0
const instant = (value: unknown): value is string => text(value) && Number.isFinite(Date.parse(value))
const optionalInstant = (value: unknown): value is string | null => value === null || instant(value)
const digest = (value: unknown): value is string => (
  typeof value === 'string' && /^[0-9a-f]{64}$/.test(value)
)
const close = (left: number, right: number): boolean => (
  Math.abs(left - right) <= Math.max(1e-9, Math.max(Math.abs(left), Math.abs(right)) * 1e-10)
)
const stringArray = (value: unknown): value is string[] => (
  Array.isArray(value) && value.every(text)
)

function validCriteria(value: unknown): value is ForwardValidationCriteria {
  return isRecord(value)
    && count(value.minDurationDays) && value.minDurationDays >= 90 && value.minDurationDays <= 3650
    && count(value.minClosedTrades) && value.minClosedTrades >= 20
    && finite(value.minNetProfitUsdt) && value.minNetProfitUsdt > 0
    && finite(value.maxTradingCostUsdt) && value.maxTradingCostUsdt >= 0
    && finite(value.maxRealizedDrawdownUsdt) && value.maxRealizedDrawdownUsdt >= 0
    && count(value.maxEvidenceGapSeconds) && value.maxEvidenceGapSeconds >= 60
    && value.maxEvidenceGapSeconds <= 86_400
    && digest(value.criteriaDigest)
}

function validStrategy(value: unknown): value is ForwardValidationStrategy {
  return isRecord(value)
    && ['sessionId', 'versionId', 'lifecycleVersionId', 'templateId', 'strategyName', 'instId', 'bar',
      'parametersDigest'].every(key => text(value[key]))
    && digest(value.strategyDigest) && digest(value.contentDigest)
    && count(value.lifecycleBoundAtMs) && value.lifecycleBoundAtMs > 0
    && (value.identityStatus === 'VERIFIED' || value.identityStatus === 'UNVERIFIED')
}

function validTrade(value: unknown): value is ForwardValidationTrade {
  return isRecord(value)
    && text(value.fillId) && text(value.billId) && text(value.orderId)
    && optionalText(value.clientOrderId) && text(value.instId)
    && (value.side === 'BUY' || value.side === 'SELL')
    && ['LONG', 'SHORT', 'NET'].includes(value.posSide as string)
    && instant(value.ts) && EXECUTIONS.includes(value.executionKind as ForwardExecutionKind)
    && optionalText(value.roundTripId) && finite(value.size) && value.size > 0
    && finite(value.pnl) && finite(value.fee) && finite(value.net)
    && close(value.net, value.pnl + value.fee)
}

function validRoundTrip(value: unknown): value is ForwardRoundTrip {
  return isRecord(value)
    && text(value.roundTripId) && text(value.instId)
    && (value.direction === 'LONG' || value.direction === 'SHORT')
    && instant(value.openedAt) && optionalInstant(value.closedAt)
    && finite(value.openQuantity) && value.openQuantity > 0
    && finite(value.closedQuantity) && value.closedQuantity >= 0
    && count(value.openFillCount) && count(value.closeFillCount)
    && finite(value.grossPnl) && finite(value.fees) && finite(value.funding) && finite(value.net)
    && TRIP_STATUSES.includes(value.status as string)
    && stringArray(value.fillIds) && stringArray(value.billIds)
    && close(value.net, value.grossPnl + value.fees + value.funding)
    && ((value.status === 'CLOSED' && close(value.closedQuantity, value.openQuantity))
      || (value.status !== 'CLOSED' && value.closedQuantity < value.openQuantity))
}

function validBaseline(value: unknown): value is ForwardBaseline {
  if (!isRecord(value) || !['WAITING_FOR_START', 'SEALED', 'FAILED'].includes(value.status as string)
    || !count(value.preStartPositionCount) || !count(value.preStartPendingOrderCount)
    || !count(value.preStartOrderCount)) return false
  if (value.status !== 'SEALED') return true
  return instant(value.frozenAt) && digest(value.positionDigest) && digest(value.orderDigest)
    && digest(value.pendingOrderDigest) && digest(value.ledgerDigest) && digest(value.sourceDigest)
}

function validCurrentHealth(value: unknown): value is ForwardCurrentHealth {
  return isRecord(value) && HEALTH.includes(value.status as ForwardRunHealth)
    && instant(value.asOf) && optionalInstant(value.lastSampledAt)
    && typeof value.fresh === 'boolean' && value.fresh === (value.status === 'HEALTHY')
    && count(value.gapCount) && count(value.faultCount)
    && count(value.interruptionCount) && count(value.restartCount)
}

function validCurrentEvaluation(value: unknown): value is ForwardCurrentEvaluation {
  return isRecord(value) && CURRENT_EVALUATIONS.includes(value.status as string)
    && typeof value.passed === 'boolean' && typeof value.blocked === 'boolean'
    && text(value.reason) && value.passed === (value.status === 'PASSED')
    && value.blocked === !value.passed
}

function validSealed(value: unknown): value is ForwardSealedResult {
  return isRecord(value)
    && text(value.acceptanceId) && value.acceptanceId === value.resultId
    && text(value.observationId) && instant(value.cutoffAt) && instant(value.windowEndAt)
    && instant(value.requiredEndAt) && value.cutoffAt === value.windowEndAt
    && text(value.modelVersion) && digest(value.criteriaDigest) && digest(value.sourceDigest)
    && digest(value.baselineDigest) && digest(value.eventDigest) && digest(value.orderDigest)
    && digest(value.fillDigest) && digest(value.billDigest)
    && CONCLUSIONS.includes(value.conclusion as string)
    && typeof value.passed === 'boolean' && value.passed === (value.conclusion === 'PASSED')
    && finite(value.netProfitUsdt) && finite(value.feeUsdt) && finite(value.fundingFeeUsdt)
    && count(value.closedRoundTripCount) && value.reconciliationVerdict === 'RECONCILED'
    && instant(value.sealedAt) && text(value.sealedBy)
    && (value.evidence === null || isRecord(value.evidence))
}

function validSample(value: unknown): value is ForwardValidationSample {
  return isRecord(value)
    && instant(value.sampledAt) && text(value.samplingKey) && text(value.sessionStatus)
    && text(value.ledgerStatus) && optionalInstant(value.ledgerCoveredFrom)
    && optionalInstant(value.ledgerCoveredTo) && text(value.versionId)
    && count(value.eventCount) && count(value.fillCount) && count(value.billCount)
    && typeof value.fillScanComplete === 'boolean' && digest(value.evidenceDigest)
}

function validGap(value: unknown): value is ForwardValidationGap {
  return isRecord(value)
    && instant(value.from) && instant(value.to)
    && Date.parse(value.from) < Date.parse(value.to)
    && finite(value.durationSeconds) && value.durationSeconds >= 0
    && close(value.durationSeconds, (Date.parse(value.to) - Date.parse(value.from)) / 1000)
    && text(value.reason)
}

function validMetrics(value: unknown): value is ForwardValidationMetrics {
  return isRecord(value)
    && count(value.matchedBillCount) && count(value.matchedFillCount)
    && count(value.openingBillCount) && count(value.closingFillCount)
    && count(value.closedTradeCount) && count(value.roundTripCount)
    && finite(value.grossRealizedPnl) && finite(value.tradingFees)
    && finite(value.fundingPnl) && finite(value.tradingCostsUsdt)
    && finite(value.netAfterCostUsdt) && finite(value.realizedDrawdownUsdt)
    && value.realizedDrawdownUsdt >= 0 && value.settlementCcy === 'USDT'
    && close(value.tradingCostsUsdt, -value.tradingFees)
    && close(value.netAfterCostUsdt, value.grossRealizedPnl + value.tradingFees + value.fundingPnl)
}

function validExcluded(value: unknown): value is ForwardValidationExcluded {
  if (!isRecord(value)) return false
  const keys = [
    'preStart', 'preStartPosition', 'preStartPendingOrder', 'preStartPositionClose',
    'lateRecord', 'manual', 'otherVersion', 'otherInstance', 'otherInstrument', 'real',
    'otherAccount', 'transfer', 'duplicateIgnored', 'ambiguousMatch', 'unattributedSettlement',
    'fundingUnattributed', 'unverifiedOrder', 'unverifiedFill', 'missingFill', 'missingBill',
    'reverseFill', 'multiCurrency', 'unclassified',
  ]
  return keys.every(key => count(value[key]))
    && finite(value.preStartPositionPnl) && finite(value.fundingExcludedUsdt)
}

export function isForwardObservation(value: unknown): value is ForwardObservation {
  if (!isRecord(value) || value.enabled !== true || value.environment !== 'DEMO'
    || value.scope !== 'FORWARD_OBSERVATION'
    || !instant(value.asOf) || !text(value.observationId) || !text(value.accountId)
    || !instant(value.startAt) || !instant(value.frozenAt) || !text(value.frozenBy)
    || !instant(value.requiredEndAt) || !instant(value.cutoffAt) || !text(value.message)
    || !STATUSES.includes(value.status as ForwardObservationStatus)
    || !HEALTH.includes(value.runHealth as ForwardRunHealth)
    || typeof value.passed !== 'boolean' || typeof value.historicalPassed !== 'boolean'
    || typeof value.requiresNewObservation !== 'boolean'
    || typeof value.currentPassBlockedByStale !== 'boolean'
    || typeof value.durationSatisfied !== 'boolean' || typeof value.sampleSatisfied !== 'boolean'
    || typeof value.windowReadyToSeal !== 'boolean'
    || !finite(value.validObservationSeconds) || value.validObservationSeconds < 0
    || !finite(value.requiredObservationSeconds) || value.requiredObservationSeconds <= 0
    || !finite(value.validObservationDays) || !finite(value.requiredObservationDays)
    || !count(value.interruptionCount) || !count(value.restartCount) || !count(value.faultCount)
    || !count(value.sessionEventCount) || !optionalInstant(value.lastSampledAt)
    || !['VERIFIED', 'UNVERIFIED'].includes(value.identityStatus as string)
    || !text(value.evidenceModelVersion) || typeof value.complete !== 'boolean'
    || !validStrategy(value.strategy) || !validCriteria(value.criteria)
    || !validMetrics(value.metrics) || !validExcluded(value.excluded)
    || !validCurrentHealth(value.currentHealth) || !validCurrentEvaluation(value.currentEvaluation)
    || !(value.sealedResult === null || validSealed(value.sealedResult))
    || !validBaseline(value.baseline)
    || !Array.isArray(value.integrityFailures) || !value.integrityFailures.every(text)
    || !Array.isArray(value.passFailures) || !value.passFailures.every(text)
    || !Array.isArray(value.warnings) || !value.warnings.every(text)
    || !Array.isArray(value.gaps) || !value.gaps.every(validGap)
    || !Array.isArray(value.samples) || !value.samples.every(validSample)
    || !Array.isArray(value.matchedTrades) || !value.matchedTrades.every(validTrade)
    || !Array.isArray(value.roundTrips) || !value.roundTrips.every(validRoundTrip)
    || !isRecord(value.sampling) || typeof value.sampling.enabled !== 'boolean'
    || !count(value.sampling.sampleDelaySeconds) || !optionalInstant(value.sampling.nextDueAt)
    || !optionalInstant(value.sampling.lastAttemptAt)) return false

  const strategy = value.strategy as ForwardValidationStrategy
  const metrics = value.metrics as ForwardValidationMetrics
  const sealed = value.sealedResult as ForwardSealedResult | null
  const baseline = value.baseline as ForwardBaseline
  const health = value.currentHealth as ForwardCurrentHealth
  const current = value.currentEvaluation as ForwardCurrentEvaluation
  if (value.identityStatus !== strategy.identityStatus
    || value.runHealth !== health.status
    || value.lastSampledAt !== health.lastSampledAt
    || value.passed !== current.passed
    || value.passed !== (current.passed && health.fresh && sealed?.passed === true
      && value.integrityFailures.length === 0 && strategy.identityStatus === 'VERIFIED')
    || value.historicalPassed !== (sealed?.passed === true)
    || value.currentPassBlockedByStale !== (sealed?.passed === true && !value.passed)
    || value.complete !== (value.integrityFailures.length === 0
      && value.validObservationSeconds >= value.requiredObservationSeconds)
    || value.requiredObservationSeconds !== value.criteria.minDurationDays * 86_400
    || !close(value.validObservationDays, value.validObservationSeconds / 86_400)
    || value.requiredObservationDays !== value.criteria.minDurationDays
    || Date.parse(value.requiredEndAt) !== Date.parse(value.startAt)
      + value.criteria.minDurationDays * 86_400_000
    || metrics.matchedFillCount !== value.matchedTrades.length
    || metrics.roundTripCount !== value.roundTrips.length
    || metrics.closedTradeCount !== value.roundTrips.filter(trip => trip.status === 'CLOSED').length
    || baseline.status === 'WAITING_FOR_START' && sealed !== null) return false

  if (value.status === 'PASSED' && !value.passed) return false
  if (value.passed) {
    if (value.status !== 'PASSED' || value.runHealth !== 'HEALTHY'
      || value.passFailures.length > 0 || value.integrityFailures.length > 0
      || sealed === null || !sealed.passed || value.identityStatus !== 'VERIFIED') return false
  }
  if (value.runHealth !== 'HEALTHY' && value.passed) return false
  const samples = value.samples as ForwardValidationSample[]
  for (let index = 1; index < samples.length; index += 1) {
    const current = samples[index]
    const previous = samples[index - 1]
    if (!current || !previous
      || Date.parse(current.sampledAt) <= Date.parse(previous.sampledAt)) return false
  }
  return true
}

function validEligibleSession(value: unknown): value is ForwardEligibleSession {
  return isRecord(value)
    && ['sessionId', 'lifecycleVersionId', 'versionId', 'accountId', 'templateId', 'strategyName',
      'instId', 'bar', 'status', 'bindingStatus', 'lifecycleState'].every(key => text(value[key]))
    && value.environment === 'DEMO' && value.lifecycleVersionId === value.versionId
    && digest(value.strategyDigest) && digest(value.contentDigest)
    && optionalInstant(value.createdAt) && count(value.existingOrderCount)
    && typeof value.canFreezeNewObservation === 'boolean'
}

function validOverview(value: UnknownRecord): value is UnknownRecord {
  return value.environment === 'DEMO' && value.scope === 'FORWARD_PROFIT_VALIDATION'
    && instant(value.asOf) && typeof value.enabled === 'boolean'
    && typeof value.readEnabled === 'boolean' && typeof value.freezeEnabled === 'boolean'
    && typeof value.samplingEnabled === 'boolean' && typeof value.accountAvailable === 'boolean'
    && text(value.message) && Array.isArray(value.observations)
    && value.observations.every(isForwardObservation)
    && Array.isArray(value.eligibleSessions)
    && value.eligibleSessions.every(validEligibleSession)
}

function validSealedLookup(value: unknown): value is ForwardSealedLookup {
  return isRecord(value) && value.enabled === true && value.environment === 'DEMO'
    && value.scope === 'FORWARD_SEALED_RESULT' && instant(value.asOf) && value.readOnly === true
    && text(value.acceptanceId) && text(value.observationId) && text(value.accountId)
    && text(value.sessionId) && text(value.lifecycleVersionId) && digest(value.strategyDigest)
    && text(value.message) && validSealed(value.acceptance)
    && value.acceptanceId === value.acceptance.acceptanceId
}

function payload(response: unknown): unknown {
  if (isRecord(response) && !('scope' in response) && 'data' in response) return response.data
  return response
}

export function normalizeForwardValidationResponse(response: unknown): ForwardValidationOverview {
  const data = payload(response)
  if (!isRecord(data) || !validOverview(data)) throw Error('前向盈利验证响应校验失败。')
  return data as unknown as ForwardValidationOverview
}

export function normalizeForwardObservation(response: unknown): ForwardObservation {
  const data = payload(response)
  if (!isForwardObservation(data)) throw Error('前向观察响应校验失败。')
  return data
}

export function normalizeForwardSealedLookup(response: unknown): ForwardSealedLookup {
  const data = payload(response)
  if (!validSealedLookup(data)) throw Error('前向验收凭证响应校验失败。')
  return data
}

export function forwardValidationPath(observationId?: string, sample = false): string {
  const base = '/quant/live/forward-observations'
  if (!observationId) return base
  return `${base}/${encodeURIComponent(observationId)}${sample ? '/sample' : ''}`
}

export function forwardSealedResultPath(resultId: string): string {
  return `/quant/live/forward-sealed-results/${encodeURIComponent(resultId)}`
}

export function createForwardValidationController(
  client: ForwardValidationClient,
  onStateChange?: (state: ForwardValidationPanelState) => void,
): ForwardValidationController {
  let state: ForwardValidationPanelState = {
    overview: null, selected: null, sealedLookup: null, loading: false, error: '',
  }
  const publish = (next: ForwardValidationPanelState): void => {
    state = next
    onStateChange?.({ ...state })
  }
  const loadOverview = async (): Promise<ForwardValidationOverview> => {
    const overview = normalizeForwardValidationResponse(await client.get(forwardValidationPath()))
    publish({ ...state, overview, error: '' })
    return overview
  }
  const loadObservation = async (observationId: string): Promise<ForwardObservation> => {
    const observation = normalizeForwardObservation(await client.get(forwardValidationPath(observationId)))
    const overview = state.overview
    if (overview?.accountAvailable) {
      const exists = overview.observations.some(item => item.observationId === observation.observationId)
      publish({
        ...state,
        overview: exists ? overview : { ...overview, observations: [observation, ...overview.observations] },
        selected: observation,
      })
    } else publish({ ...state, selected: observation })
    return observation
  }
  const run = async (operation: () => Promise<void>): Promise<void> => {
    publish({ ...state, loading: true, error: '' })
    try {
      await operation()
    } catch {
      publish({ ...state, loading: false, error: '前向盈利验证读取或操作失败，未据缺失数据判定通过。' })
      return
    }
    publish({ ...state, loading: false })
  }
  return {
    async load(observationId?: string) {
      await run(async () => {
        const overview = await loadOverview()
        const target = observationId ?? state.selected?.observationId
          ?? overview.observations[0]?.observationId
        if (target) await loadObservation(target)
        else publish({ ...state, selected: null })
      })
    },
    async select(observationId: string) {
      await run(async () => { await loadObservation(observationId) })
    },
    async freeze(input: UnknownRecord) {
      await run(async () => {
        const frozen = normalizeForwardObservation(await client.post(forwardValidationPath(), input))
        await loadOverview()
        publish({ ...state, selected: frozen })
      })
    },
    async sample(observationId: string) {
      await run(async () => {
        const sampled = normalizeForwardObservation(
          await client.post(forwardValidationPath(observationId, true)),
        )
        await loadOverview()
        publish({ ...state, selected: sampled })
      })
    },
    async lookupSealed(resultId: string) {
      await run(async () => {
        const lookup = normalizeForwardSealedLookup(await client.get(forwardSealedResultPath(resultId)))
        publish({ ...state, sealedLookup: lookup })
      })
    },
    getState: () => ({ ...state }),
  }
}
