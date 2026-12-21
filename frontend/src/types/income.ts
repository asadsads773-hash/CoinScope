export type TradingEnvironment = 'DEMO' | 'REAL'
export type IncomeScope = 'ACCOUNT_LINEAR_SWAP_7D'
export type TradeCostScope = 'TRADE_COST_7D'
export type StrategyIncomeScope = 'DEMO_STRATEGIES_7D' | 'REAL_STRATEGIES_7D'
export type Sha256Digest = string

export interface IncomeEnvelope {
  currency: 'USDT'
  scope: IncomeScope
  environment: TradingEnvironment
  from: string
  asOf: string
  asOfMillis: number
  complete: boolean
  [field: string]: unknown
}

export interface IncomeTransferCounts {
  currency: 'USDT'
  billCount: number
  transferInCount: number
  transferOutCount: number
}

export interface IncomeTransfers extends IncomeTransferCounts {
  transferIn: number
  transferOut: number
  netExternalFlow: number
}

export interface UnavailableIncomeTransfers extends IncomeTransferCounts {
  transferIn: null
  transferOut: null
  netExternalFlow: null
}

export interface IncomeReconciliation {
  complete: boolean
  formula: string
  balanceFormula: string
  incomeScanComplete: boolean
  transferScanComplete: boolean
  balanceComplete: boolean
  balanceReconciled: boolean
  tradeBillCount: number
  fundingBillCount: number
  transferInCount: number
  transferOutCount: number
  unclassifiedBillCount: number
  uniqueBillCount: number
  duplicateIgnoredCount: number
  rowBalanceDifferenceCount: number
  computedNetRealizedPnl: number | null
  reportedNetRealizedPnl: number | null
  difference: number | null
  netExternalFlow: number | null
  reportedBalanceChange: number | null
  unexplainedBalanceChange: number | null
  billSetDigest: Sha256Digest | null
}

export interface CompleteIncomeReconciliation extends IncomeReconciliation {
  complete: true
  incomeScanComplete: true
  transferScanComplete: true
  balanceComplete: true
  balanceReconciled: true
  unclassifiedBillCount: 0
  rowBalanceDifferenceCount: 0
  computedNetRealizedPnl: number
  reportedNetRealizedPnl: number
  difference: 0
  netExternalFlow: number
  reportedBalanceChange: number
  unexplainedBalanceChange: 0
  billSetDigest: Sha256Digest
}

export interface IncomeMarketDay {
  instId: string
  billCount: number
  grossRealizedPnl: number
  tradingFees: number
  fundingPnl: number
  netRealizedPnl: number
}

export interface IncomeCalendarDay {
  date: string
  partial: boolean
  netRealizedPnl: number
  markets: IncomeMarketDay[]
}

export interface CompleteIncome {
  currency: 'USDT'
  scope: IncomeScope
  environment: TradingEnvironment
  from: string
  asOf: string
  asOfMillis: number
  complete: true
  billCount: number
  incomeBillCount: number
  transferBillCount: number
  totalBillCount: number
  duplicateIgnoredCount: number
  unclassifiedBillCount: 0
  grossRealizedPnl: number
  tradingFees: number
  fundingPnl: number
  netRealizedPnl: number
  transfers: IncomeTransfers
  reconciliation: CompleteIncomeReconciliation
  calendar: IncomeCalendarDay[]
  message: string
}

export interface IncomeAudit {
  uniqueBillCount: number | null
  duplicateIgnoredCount: number | null
  unclassifiedBillCount: number | null
  rowBalanceDifferenceCount: number | null
  billSetDigest: Sha256Digest | null
}

export interface IncompleteIncomePanel {
  complete: false
  asOf: string
  message: string
  audit: IncomeAudit | null
  netRealizedPnl?: never
  grossRealizedPnl?: never
  tradingFees?: never
  fundingPnl?: never
  transfers?: never
  reconciliation?: never
  calendar?: never
}

export type IncomePanelIncome = CompleteIncome | IncompleteIncomePanel

export interface StrategyIncomeItem {
  sessionId: string
  instId: string
  templateId: string
  strategyName: string
  bar: string
  tradeBillCount: number
  grossRealizedPnl: number
  tradingFees: number
  reconciled: boolean
  fundingPnl: number | null
  netRealizedPnl: number | null
}

export interface StrategyIncome {
  currency: 'USDT'
  environment: TradingEnvironment
  scope: StrategyIncomeScope
  from: string
  asOf: string
  complete: boolean
  unattributedFundingPnl: number
  unattributedNetRealizedPnl: number | null
  strategies: StrategyIncomeItem[]
}

export type IncomeAttributionScope = 'INCOME_ATTRIBUTION_7D'
export type AttributionKind = 'STRATEGY' | 'MANUAL' | 'UNMATCHED' | 'FUNDING_UNALLOCATED'
export type AttributionDimensionKey = 'market' | 'direction' | 'strategy'
export type AttributionDirection = 'LONG' | 'SHORT' | 'UNATTRIBUTED'

export interface IncomeAttributionRow {
  key: string
  label: string
  kind: AttributionKind
  instId: string
  direction: AttributionDirection | null
  billCount: number
  grossRealizedPnl: number
  tradingFees: number
  fundingPnl: number
  netRealizedPnl: number
  attributed: boolean
  sessionId: string | null
  strategyVersionId: string | null
  strategyName: string | null
  templateId: string | null
  bar: string | null
  parametersDigest: string | null
  frozenAt: string | null
}

export interface IncomeAttributionDimension {
  dimension: 'MARKET' | 'DIRECTION' | 'STRATEGY'
  attributedNet: number
  unattributedNet: number
  totalNet: number
  difference: number
  reconciles: boolean
  rows: IncomeAttributionRow[]
}

export interface IncomeAttributionItem {
  billId: string
  ts: number
  instId: string
  subType: string
  trade: boolean
  funding: boolean
  pnl: number
  fee: number
  net: number
  balanceChange: number
  attributionKind: AttributionKind
  reason: string
  matchSource: string
  sessionId: string | null
  strategyVersionId: string | null
  strategyName: string | null
  templateId: string | null
  bar: string | null
  direction: AttributionDirection | string | null
  orderId: string | null
  clientOrderId: string | null
  fillId: string | null
  price: number | null
  volume: number | null
}

export interface IncomeAttributionReason {
  code: string
  label: string
  kind: AttributionKind
  billCount: number
  netRealizedPnl: number
}

export interface FrozenStrategyVersion {
  versionId: string
  sessionId: string
  strategyName: string
  templateId: string
  instId: string
  bar: string
  parametersDigest: string
  frozenAt: string
  snapshotSource: string
}

export interface IncomeAttributionDimensions {
  market: IncomeAttributionDimension
  direction: IncomeAttributionDimension
  strategy: IncomeAttributionDimension
}

export interface CompleteIncomeAttribution {
  currency: 'USDT'
  scope: IncomeAttributionScope
  environment: TradingEnvironment
  from: string
  asOf: string
  asOfMillis: number
  complete: true
  billCount: number
  tradeBillCount: number
  fundingBillCount: number
  netRealizedPnl: number
  grossRealizedPnl: number
  tradingFees: number
  fundingPnl: number
  fillCount: number
  fillDuplicateIgnoredCount: number
  fillScanComplete: true
  fillSetDigest: Sha256Digest | null
  billSetDigest: Sha256Digest | null
  accountId: string
  dimensions: IncomeAttributionDimensions
  items: IncomeAttributionItem[]
  reasons: IncomeAttributionReason[]
  frozenVersions: FrozenStrategyVersion[]
  message: string
}

export interface IncompleteIncomeAttribution {
  currency: 'USDT'
  scope: IncomeAttributionScope
  environment: TradingEnvironment
  from: string
  asOf: string
  asOfMillis: number
  complete: false
  message: string
  netRealizedPnl?: never
  dimensions?: never
  items?: never
}

export type IncomeAttribution = CompleteIncomeAttribution | IncompleteIncomeAttribution

export interface NormalizedIncomePanel {
  income: IncomePanelIncome
  strategyIncome: StrategyIncome | null
  attribution: IncomeAttribution | null
}

export interface TradeCostEnvelope {
  environment: TradingEnvironment
  currency: 'USDT'
  scope: TradeCostScope
  from: string
  asOf: string
  asOfMillis: number
  complete: boolean
  costTreatment: 'BILL_ACTUAL_PLUS_ANALYSIS_ONLY_ESTIMATE'
  fundingTreatment: 'ACCOUNT_FUNDING_NOT_ALLOCATED_TO_FILL'
  [field: string]: unknown
}

export interface TradeCostEstimatePolicy {
  source: 'PERSISTED_ORDER_INTENT_ARRIVAL_BOOK'
  maxQuoteAgeMillis: 65000
  immediatePolicies: Array<'FOK_ENTRY' | 'IOC_EXIT'>
  passiveOrdersEstimated: false
  positiveSign: 'ADVERSE'
}

export interface TradeCostActual {
  realizedPnl: number
  feeSigned: number
  balanceChange: number
  netAfterFee: number
}

export interface TradeCostExecution {
  price: number
  contracts: number
  contractValue: number
  baseQuantity: number
  notionalUsdt: number
  source: 'FILL_HISTORY'
}

export interface TradeCostReference {
  source: 'ARRIVAL_BOOK'
  usedForExecutionEstimate: boolean
  reason: string | null
  quoteAt: string
  quoteAtMillis: number
  quoteLagMillis: number
  bid: number
  ask: number
  mid: number
  nearTouch: number
  quotedSpreadPrice: number
  quotedSpreadBps: number
}

export interface TradeCostEstimate {
  benchmark: 'ORDER_INTENT_QUOTE_MID'
  costSign: 'POSITIVE_ADVERSE'
  includedInActualNet: false
  halfSpreadBps: number
  halfSpreadUsdt: number
  slippageBps: number
  slippageUsdt: number
  totalDeviationBps: number
  totalDeviationUsdt: number
}

export interface TradeCostReconciliation {
  fillMatched: boolean
  billIdMatched: boolean | null
  feeMatched: boolean | null
  realizedPnlMatched: boolean | null
  priceQuantityMatched: boolean | null
  reconciled: boolean
}

export type TradeCostPositionEffect = 'OPEN' | 'CLOSE' | 'UNKNOWN'
export type TradeCostSide = 'BUY' | 'SELL' | 'UNKNOWN'

export interface TradeCostItem {
  billId: string
  billTs: number
  instId: string
  orderId: string
  clientOrderId: string | null
  exchangeTradeId: string | null
  fillId: string | null
  positionEffect: TradeCostPositionEffect
  side: TradeCostSide
  actual: TradeCostActual
  execution: TradeCostExecution | null
  reference: TradeCostReference | null
  estimated: TradeCostEstimate | null
  estimateUnavailableReason: string | null
  reconciliation: TradeCostReconciliation
}

export interface TradeCostFormulas {
  baseQuantity: number
  halfSpreadPrice: number
  residualPrice: number
  totalPrice: number
  totalDeviationPrice: number
  counterpartyPrice: number
  halfSpreadBps: number
  halfSpreadUsdt: number
  slippageBps: number
  slippageUsdt: number
  totalDeviationBps: number
  totalDeviationUsdt: number
}

export interface CompleteTradeCosts {
  environment: TradingEnvironment
  currency: 'USDT'
  scope: TradeCostScope
  from: string
  asOf: string
  asOfMillis: number
  complete: true
  costTreatment: 'BILL_ACTUAL_PLUS_ANALYSIS_ONLY_ESTIMATE'
  fundingTreatment: 'ACCOUNT_FUNDING_NOT_ALLOCATED_TO_FILL'
  estimatePolicy: TradeCostEstimatePolicy
  billSetDigest: Sha256Digest
  fillSetDigest: Sha256Digest
  fillScanComplete: true
  fillDuplicateIgnoredCount: number
  tradeBillCount: number
  fillCount: number
  itemCount: number
  matchedFillCount: number
  estimatedCount: number
  truncated: boolean
  items: TradeCostItem[]
  message: string
}

export interface TradeCostAudit {
  tradeBillCount: number | null
  fillCount: number | null
  itemCount: number | null
  matchedFillCount: number | null
  estimatedCount: number | null
  fillScanComplete: boolean | null
  truncated: boolean | null
  billSetDigest: Sha256Digest | null
  fillSetDigest: Sha256Digest | null
}

export interface IncompleteTradeCostPanel {
  complete: false
  environment: TradingEnvironment
  currency: 'USDT'
  scope: TradeCostScope
  from: string
  asOf: string
  message: string
  audit: TradeCostAudit
  items?: never
  actual?: never
  estimated?: never
  execution?: never
}

export type TradeCostPanelReport = CompleteTradeCosts | IncompleteTradeCostPanel

export interface TradeCostPanelState {
  report: TradeCostPanelReport | null
  selectedIndex: number
  error: string
  loading: boolean
}
