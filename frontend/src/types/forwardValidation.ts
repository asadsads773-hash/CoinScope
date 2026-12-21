export type ForwardObservationStatus =
  | 'RUNNING_HEALTHY'
  | 'OBSERVING'
  | 'INSUFFICIENT_SAMPLE'
  | 'PASSED'
  | 'FAILED'

export type ForwardRunHealth =
  | 'HEALTHY'
  | 'STALE'
  | 'DEGRADED'
  | 'STOPPED'
  | 'UNKNOWN'
  | 'NOT_STARTED'

export type ForwardIdentityStatus = 'VERIFIED' | 'UNVERIFIED'

export interface ForwardValidationCriteria {
  minDurationDays: number
  minClosedTrades: number
  minNetProfitUsdt: number
  maxTradingCostUsdt: number
  maxRealizedDrawdownUsdt: number
  maxEvidenceGapSeconds: number
  criteriaDigest: string
}

export interface ForwardValidationStrategy {
  sessionId: string
  versionId: string
  lifecycleVersionId: string
  templateId: string
  strategyName: string
  instId: string
  bar: string
  parametersDigest: string
  strategyDigest: string
  contentDigest: string
  lifecycleBoundAtMs: number
  identityStatus: ForwardIdentityStatus
}

export interface ForwardValidationMetrics {
  matchedBillCount: number
  matchedFillCount: number
  openingBillCount: number
  closingFillCount: number
  closedTradeCount: number
  roundTripCount: number
  grossRealizedPnl: number
  tradingFees: number
  fundingPnl: number
  tradingCostsUsdt: number
  netAfterCostUsdt: number
  realizedDrawdownUsdt: number
  settlementCcy: 'USDT'
}

export interface ForwardValidationExcluded {
  preStart: number
  preStartPosition: number
  preStartPendingOrder: number
  preStartPositionClose: number
  preStartPositionPnl: number
  lateRecord: number
  manual: number
  otherVersion: number
  otherInstance: number
  otherInstrument: number
  real: number
  otherAccount: number
  transfer: number
  duplicateIgnored: number
  ambiguousMatch: number
  unattributedSettlement: number
  fundingUnattributed: number
  fundingExcludedUsdt: number
  unverifiedOrder: number
  unverifiedFill: number
  missingFill: number
  missingBill: number
  reverseFill: number
  multiCurrency: number
  unclassified: number
}

export interface ForwardValidationGap {
  from: string
  to: string
  durationSeconds: number
  reason: string
}

export interface ForwardValidationSample {
  sampledAt: string
  samplingKey: string
  sessionStatus: string
  ledgerStatus: string
  ledgerCoveredFrom: string | null
  ledgerCoveredTo: string | null
  versionId: string
  eventCount: number
  fillCount: number
  billCount: number
  fillScanComplete: boolean
  evidenceDigest: string
}

export type ForwardExecutionKind = 'OPEN' | 'CLOSE' | 'PRESTART_CLOSE' | 'REVERSE_OPEN'

export interface ForwardValidationTrade {
  fillId: string
  billId: string
  orderId: string
  clientOrderId: string | null
  instId: string
  side: 'BUY' | 'SELL'
  posSide: 'LONG' | 'SHORT' | 'NET'
  ts: string
  executionKind: ForwardExecutionKind
  roundTripId: string | null
  size: number
  pnl: number
  fee: number
  net: number
}

export type ForwardRoundTripStatus = 'OPEN' | 'PARTIALLY_CLOSED' | 'CLOSED'

export interface ForwardRoundTrip {
  roundTripId: string
  instId: string
  direction: 'LONG' | 'SHORT'
  openedAt: string
  closedAt: string | null
  openQuantity: number
  closedQuantity: number
  openFillCount: number
  closeFillCount: number
  grossPnl: number
  fees: number
  funding: number
  net: number
  status: ForwardRoundTripStatus
  fillIds: string[]
  billIds: string[]
}

export interface ForwardBaseline {
  status: 'WAITING_FOR_START' | 'SEALED' | 'FAILED'
  frozenAt?: string
  preStartPositionCount: number
  preStartPendingOrderCount: number
  preStartOrderCount: number
  positionDigest?: string
  orderDigest?: string
  pendingOrderDigest?: string
  ledgerDigest?: string
  sourceDigest?: string
}

export interface ForwardCurrentHealth {
  status: ForwardRunHealth
  asOf: string
  lastSampledAt: string | null
  fresh: boolean
  gapCount: number
  faultCount: number
  interruptionCount: number
  restartCount: number
}

export type ForwardCurrentEvaluationStatus =
  | 'PASSED'
  | 'EVIDENCE_STALE'
  | 'RUNNING_HEALTHY'
  | 'OBSERVING'
  | 'INSUFFICIENT_SAMPLE'
  | 'FAILED'

export interface ForwardCurrentEvaluation {
  status: ForwardCurrentEvaluationStatus
  passed: boolean
  blocked: boolean
  reason: string
}

export type ForwardSealedConclusion =
  | 'PASSED'
  | 'FAILED'
  | 'INSUFFICIENT_SAMPLE'

export interface ForwardSealedResult {
  acceptanceId: string
  resultId: string
  observationId: string
  cutoffAt: string
  windowEndAt: string
  requiredEndAt: string
  modelVersion: string
  criteriaDigest: string
  sourceDigest: string
  baselineDigest: string
  eventDigest: string
  orderDigest: string
  fillDigest: string
  billDigest: string
  conclusion: ForwardSealedConclusion
  passed: boolean
  netProfitUsdt: number
  feeUsdt: number
  fundingFeeUsdt: number
  closedRoundTripCount: number
  reconciliationVerdict: 'RECONCILED'
  sealedAt: string
  sealedBy: string
  evidence: Record<string, unknown> | null
}

export interface ForwardSealedLookup {
  enabled: true
  environment: 'DEMO'
  scope: 'FORWARD_SEALED_RESULT'
  asOf: string
  readOnly: true
  acceptanceId: string
  observationId: string
  accountId: string
  sessionId: string
  lifecycleVersionId: string
  strategyDigest: string
  message: string
  acceptance: ForwardSealedResult
}

export interface ForwardObservation {
  enabled: true
  environment: 'DEMO'
  scope: 'FORWARD_OBSERVATION'
  asOf: string
  observationId: string
  accountId: string
  startAt: string
  frozenAt: string
  frozenBy: string
  requiredEndAt: string
  cutoffAt: string
  status: ForwardObservationStatus
  runHealth: ForwardRunHealth
  passed: boolean
  historicalPassed: boolean
  requiresNewObservation: boolean
  currentPassBlockedByStale: boolean
  durationSatisfied: boolean
  sampleSatisfied: boolean
  windowReadyToSeal: boolean
  validObservationSeconds: number
  requiredObservationSeconds: number
  validObservationDays: number
  requiredObservationDays: number
  interruptionCount: number
  restartCount: number
  faultCount: number
  sessionEventCount: number
  lastSampledAt: string | null
  identityStatus: ForwardIdentityStatus
  evidenceModelVersion: string
  strategy: ForwardValidationStrategy
  criteria: ForwardValidationCriteria
  metrics: ForwardValidationMetrics
  excluded: ForwardValidationExcluded
  currentHealth: ForwardCurrentHealth
  currentEvaluation: ForwardCurrentEvaluation
  sealedResult: ForwardSealedResult | null
  baseline: ForwardBaseline
  integrityFailures: string[]
  passFailures: string[]
  warnings: string[]
  gaps: ForwardValidationGap[]
  samples: ForwardValidationSample[]
  matchedTrades: ForwardValidationTrade[]
  roundTrips: ForwardRoundTrip[]
  complete: boolean
  sampling: {
    enabled: boolean
    sampleDelaySeconds: number
    nextDueAt: string | null
    lastAttemptAt: string | null
  }
  message: string
}

export interface ForwardEligibleSession {
  sessionId: string
  lifecycleVersionId: string
  versionId: string
  accountId: string
  environment: 'DEMO'
  templateId: string
  strategyName: string
  instId: string
  bar: string
  status: string
  strategyDigest: string
  contentDigest: string
  bindingStatus: 'BOUND' | 'LEGACY_UNVERIFIED' | string
  lifecycleState: string
  createdAt: string | null
  existingOrderCount: number
  canFreezeNewObservation: boolean
}

export interface ForwardValidationOverview {
  enabled: boolean
  environment: 'DEMO'
  scope: 'FORWARD_PROFIT_VALIDATION'
  asOf: string
  readEnabled: boolean
  freezeEnabled: boolean
  samplingEnabled: boolean
  sealedLookupEnabled?: boolean
  accountAvailable: boolean
  message: string
  observations: ForwardObservation[]
  eligibleSessions: ForwardEligibleSession[]
}
