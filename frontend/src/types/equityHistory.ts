import type { TradingEnvironment } from './income.ts'

export type { TradingEnvironment } from './income.ts'

export type EquityHistoryScope = 'ACCOUNT_EQUITY_HISTORY'
export type EquityHistoryIdentityStatus = 'VERIFIED' | 'PENDING_VERIFICATION'

export interface EquityHistoryComparisonAnchor {
  sampledAt: string
  sampledAtMs: number
  bucketStart: string
  bucketStartMs: number
  outsideQueryWindow: true
  equity: number | null
  complete: boolean
}

export interface EquityHistoryPoint {
  bucketStart: string
  bucketStartMs: number
  bucketEnd: string
  bucketEndMs: number
  recorded: boolean
  sampledAt: string | null
  sampledAtMs: number | null
  equity: number | null
  marginUsed: number | null
  marginSource: string | null
  valuationComplete: boolean
  marginComplete: boolean
  flowComplete: boolean
  flowFrom: string | null
  netExternalFlow: number | null
  externalFlowIn: number | null
  externalFlowOut: number | null
  flowBillCount: number | null
  flowDigest: string | null
  equityChangeSincePrevious: number | null
  transferAdjustedChangeSincePrevious: number | null
  comparisonFrom: string | null
  comparisonAnchorOutsideWindow: boolean
  complete: boolean
  reasonCode: string | null
}

export interface EquityHistoryGap {
  from: string
  to: string
  bucketCount: number
  reason: string
}

export interface EquityHistoryReport {
  enabled: boolean
  environment: TradingEnvironment
  scope: EquityHistoryScope
  currency: 'USDT'
  accountId: string | null
  identityStatus: EquityHistoryIdentityStatus
  from: string
  to: string
  generatedAt: string
  timeSemantics: string
  bucketSeconds: number
  complete: boolean
  coverageComplete: boolean
  pointCount: number
  recordedBucketCount: number
  missingBucketCount: number
  incompleteRecordCount: number
  gapCount: number
  excludedSampleCount: number
  outsideWindowAnchorCount: 0 | 1
  comparisonAnchor: EquityHistoryComparisonAnchor | null
  message: string
  points: EquityHistoryPoint[]
  gaps: EquityHistoryGap[]
}

export interface EquityHistoryPanelState {
  report: EquityHistoryReport | null
  error: string
  loading: boolean
}

export interface EquityChartPoint {
  bucketStart: string
  recorded: boolean
  equity: number | null
  transferAdjustedChangeSincePrevious: number | null
}
