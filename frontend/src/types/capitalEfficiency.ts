import type { TradingEnvironment } from './income.ts'

export type { TradingEnvironment } from './income.ts'

export type CapitalEfficiencyScope = 'ACCOUNT_CAPITAL_EFFICIENCY'

export interface CapitalEfficiencyGap {
  from: string
  to: string
  durationMilliseconds: number
  reason: string
}

export interface CapitalEfficiencySegment {
  from: string
  to: string
  durationMilliseconds: number
}

export interface CapitalEfficiencyCoverage {
  complete: boolean
  coverageMilliseconds: number
  coverageSeconds: number
  coverageRatio: number
  expiredMilliseconds?: number
  gapCount: number
  gaps: CapitalEfficiencyGap[]
  coveredSegments?: CapitalEfficiencySegment[]
  expiredSegments?: CapitalEfficiencyGap[]
}

export interface CapitalEfficiencySamples {
  inputCount: number
  uniqueCount: number
  validMarginCount: number
  duplicateIgnoredCount: number
  conflictingDuplicateCount: number
  validIntervalCount: number
  zeroMarginIntervalCount: number
  outsideAnchorUsed?: boolean
}

export interface CapitalEfficiencyDenominator {
  available: boolean
  capitalTimeUsdtSeconds: number | null
  capitalTimeUsdtHours: number | null
  averageOccupiedUsdt: number | null
  zeroMarginCovered: boolean
}

export interface CapitalEfficiencyWatermark {
  syncStatus: string
  syncPhase: string | null
  committed: boolean
  reused: boolean
  queryCovered: boolean
  windowFrom: string | null
  windowTo: string | null
  coveredFrom: string | null
  coveredTo: string | null
  runId: string | null
  reasonCode: string | null
}

export interface CapitalEfficiencyNumerator {
  from: string
  to: string
  environment: TradingEnvironment
  accountId: string | null
  currency: 'USDT'
  complete: boolean
  reasonCode: string | null
  billCount: number
  tradeBillCount: number
  fundingBillCount: number
  transferBillCount: number
  unclassifiedBillCount: number
  netRealizedPnl: number | null
  grossRealizedPnl: number | null
  tradingFees: number | null
  fundingPnl: number | null
  transferIn: number | null
  transferOut: number | null
  netExternalFlow: number | null
  billSetDigest: string | null
  watermark?: CapitalEfficiencyWatermark
}

export interface CapitalEfficiencyResult {
  available: boolean
  zeroDenominator: boolean
  annualization: 'NONE'
  ratio: number | null
  percent: number | null
}

export interface CapitalEfficiencyReport {
  enabled: boolean
  scope: CapitalEfficiencyScope
  environment: TradingEnvironment
  currency: 'USDT'
  accountId: string | null
  from: string
  to: string
  requestedFrom: string | null
  requestedTo: string
  generatedAt: string
  windowSeconds: number
  bucketSeconds: number
  maxGapSeconds: number
  coverageComplete: boolean
  scopeAligned: boolean
  complete: boolean
  efficiencyAvailable: boolean
  zeroDenominator: boolean
  zeroMarginCovered: boolean
  definition: string
  intervalRule: string
  formula: string
  efficiencyFormula: string
  coverage: CapitalEfficiencyCoverage
  samples: CapitalEfficiencySamples
  denominator: CapitalEfficiencyDenominator
  numerator: CapitalEfficiencyNumerator
  efficiency: CapitalEfficiencyResult
  reasonCodes: string[]
  message: string
}

export interface CapitalEfficiencyPanelState {
  report: CapitalEfficiencyReport | null
  error: string
  loading: boolean
}
