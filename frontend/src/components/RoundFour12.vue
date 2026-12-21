<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import api from '../utils/api'

const props = defineProps({ offlineReport: Object })
const embedded = props.offlineReport !== undefined
const latest = shallowRef(null)
const loading = ref(false)
const error = ref('')
const leverageChoice = ref('BTC')
const sizingChoice = ref('BTC')
const exitChoice = ref('fixed_stop')

const symbols = ['BTC', 'QQQ', 'SPY', 'XAU']
const requiredSymbols = ['BTC-USDT-SWAP', 'QQQ-USDT-SWAP', 'SPY-USDT-SWAP', 'XAU-USDT-SWAP']
const checkpoints = ['startup', 'pre_entry', 'new_instance', 'recovery', 'config_change']
const exitFamilies = [
  'fixed_stop', 'atr_stop', 'support_resistance_failure', 'trailing_take_profit',
  'partial_take_profit', 'time_exit', 'market_regime_change', 'signal_decay',
]
const circuitLevels = ['normal', 'daily_paused', 'weekly_paused', 'risk_reduced', 'open_halted', 'protected']
const operationalFaults = [
  'disconnect', 'market_stale', 'balance_mismatch', 'position_mismatch',
  'external_leverage_change', 'duplicate_order', 'extreme_slippage', 'insufficient_margin',
]
const severeFaults = [
  'balance_mismatch', 'duplicate_order', 'external_leverage_change', 'extreme_slippage',
  'insufficient_margin', 'position_mismatch',
]
const promotionStages = ['L0', 'L1', 'L2', 'L3', 'L4', 'L5']
const reviewGates = [
  'benchmark', 'marketRegimes', 'removeBestTrade', 'doubleCost',
  'monthlyAndAnnualConcentration', 'capital200Applicability',
  'effectiveIndependentSamples', 'multiplicityAndSelectionBias',
  'l3Prospective', 'l4SimulationReconciliation',
]
const symbolsZh = { BTC: '比特币', QQQ: '纳指 ETF', SPY: '标普 500 ETF', XAU: '黄金' }
const checkpointNames = {
  startup: '启动', pre_entry: '入场前', new_instance: '新实例',
  recovery: '恢复', config_change: '配置变更',
}
const actionNames = {
  entry: '首笔入场', add: '加仓', partial_take_profit: '部分止盈', derisk: '减仓',
  close: '全平', rejected: '拒绝', hold_both: '双向持有', close_existing: '关闭旧仓',
  reduce_existing: '缩减旧仓', hold_existing: '维持旧仓',
}
const levelNames = {
  normal: '正常', daily_paused: '日内暂停', weekly_paused: '周度暂停',
  risk_reduced: '降风险', open_halted: '停止新开', protected: '保护锁定',
}
const familyNames = {
  fixed_stop: '固定止损', atr_stop: 'ATR 止损', support_resistance_failure: '支撑/阻力失效',
  trailing_take_profit: '移动止盈', partial_take_profit: '分批止盈', time_exit: '时间退出',
  market_regime_change: '市场状态切换', signal_decay: '信号衰减',
}
const faultNames = {
  disconnect: '断线', market_stale: '行情过期', balance_mismatch: '余额不一致',
  position_mismatch: '持仓不一致', external_leverage_change: '外部改杠杆',
  duplicate_order: '重复订单', extreme_slippage: '极端滑点', insufficient_margin: '保证金不足',
}
const exitReasonNames = {
  end_of_data: '样本结束', stop_loss: '止损', gap_stop: '跳空止损',
  support_failure: '支撑失效', resistance_failure: '阻力失效', time_exit: '时间退出',
  market_regime_change: '市场状态切换', signal_decay: '信号衰减', partial_take_profit: '部分止盈',
}
const reasonNames = {
  exchange_query_unavailable: '交易所杠杆查询不可用',
  leverage_mismatch: '交易所杠杆与配置不一致',
  strategy_leverage_change_forbidden: '策略不得更改杠杆',
  existing_expectancy_unverified: '旧仓期望未核验',
  candidate_expectancy_unverified: '新候选期望未核验',
  existing_expectancy_not_positive: '旧仓期望非正',
  shared_budget_unavailable: '共享预算不可用',
  duplicate_signal: '重复信号',
  unverified_evidence: '证据未核验',
  maximum_three_batches: '最多三批',
  batch_exceeds_plan: '超出批次计划',
  batch_not_predeclared: '未预先声明批次',
  averaging_down_forbidden: '禁止向下摊平',
  loss_doubling_forbidden: '禁止扩大亏损',
  stop_widened: '止损被扩大',
  below_minimum_order: '低于最小订单',
  cash_buffer_breached: '现金缓冲不足',
  cash_buffer: '现金缓冲不足',
  correlated_group_risk: '相关组风险超限',
  product_risk: '单品风险超限',
  total_risk: '总风险超限',
  trade_risk: '单笔风险超限',
  net_exposure: '净敞口超限',
  not_executable: '不可执行',
  data_not_fresh: '数据不新鲜',
  evidence_unverified: '证据未核验',
  current_regime_unknown: '当前市场状态未知',
  expected_net_not_positive: '期望净额非正',
  risk_adjusted_expected_net_not_positive: '风险调整净额非正',
  incremental_account_value_not_positive: '增量账户价值非正',
  positive_incremental_account_value: '增量账户价值为正',
  market_regime_admissible: '市场状态允许',
  portfolio_admission_passed: '组合准入通过',
  reconciliation_unknown: '对账状态未知',
}

const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const text = value => typeof value === 'string' && value.trim().length > 0
const boolean = value => typeof value === 'boolean'
const finite = Number.isFinite
const count = value => Number.isSafeInteger(value) && value >= 0
const positiveCount = value => Number.isSafeInteger(value) && value > 0
const positive = value => finite(value) && value > 0
const nonnegative = value => finite(value) && value >= 0
const nullableNumber = value => value === null || finite(value)
const tradeSide = value => value === 1 || value === -1
const hash = value => typeof value === 'string' && /^[a-f0-9]{64}$/i.test(value)
const iso = value => text(value) && Number.isFinite(Date.parse(value))
const timestamp = value => count(value) && value > 0 && Number.isFinite(new Date(value).getTime())
const strings = value => Array.isArray(value) && value.every(text)
const exact = (value, expected) => Array.isArray(value) && value.length === expected.length &&
  expected.every((item, index) => value[index] === item)
const sameSet = (value, expected) => Array.isArray(value) && value.length === expected.length &&
  [...value].sort().join('\u0000') === [...expected].sort().join('\u0000')
const near = (left, right, tolerance = 1e-7) => finite(left) && finite(right) &&
  Math.abs(left - right) <= tolerance * Math.max(1, Math.abs(left), Math.abs(right))
const pairs = value => Array.isArray(value) && value.every(pair =>
  Array.isArray(pair) && pair.length === 2 &&
  (text(pair[0]) || finite(pair[0])) && finite(pair[1]))
const allTrue = value => isObject(value) && Object.values(value).length > 0 &&
  Object.values(value).every(item => item === true)
const containsAll = (value, expected) => Array.isArray(value) &&
  expected.every(item => value.includes(item))

function validData(data) {
  const periods = data?.periods
  const assets = data?.assets
  const boundary = data?.accountBoundary
  const roundThree = data?.roundThree
  return data?.verifiedFrames === true && text(data.source) && hash(data.baseSha256) &&
    hash(data.framesSha256) && hash(data.framesFileSha256) && strings(data.limitations) &&
    data.limitations.length >= 5 &&
    isObject(periods) && sameSet(Object.keys(periods), ['15m', '1H', '4H', '1D', '1W']) &&
    ['15m', '1H', '4H', '1D', '1W'].every(frame => {
      const item = periods[frame]
      return isObject(item) && timestamp(item.start) && timestamp(item.end) &&
        item.start < item.end && positiveCount(item.count) && hash(item.sha256) &&
        iso(item.startUtc) && iso(item.endUtc)
    }) &&
    isObject(assets) && sameSet(Object.keys(assets), symbols) &&
    symbols.every(symbol => {
      const item = assets[symbol]
      const metadata = item?.contractMetadataSnapshot
      return isObject(item) && text(item.instrument) && item.state === 'live' &&
        text(item.permission) && item.eligible === false &&
        [item.unit, item.lot, item.minimum, item.tick, item.minNotional, item.spreadBps,
          item.medianQuote15m, item.weekendMedian15m, item.funding].every(nonnegative) &&
        timestamp(item.quoteAt) && count(item.zeroVolume15m) &&
        isObject(metadata) && ['ctVal', 'lotSz', 'minSz', 'tickSz'].every(key => positive(metadata[key]))
    }) &&
    isObject(roundThree) && text(roundThree.source) && hash(roundThree.fileSha256) &&
    hash(roundThree.fingerprint) && ['V12.3-round3-3','V12.3-round3-4'].includes(roundThree.schemaVersion) &&
    roundThree.framesSha256 === data.framesSha256 &&
    roundThree.sourceFramesFileSha256 === data.framesFileSha256 &&
    isObject(boundary) && boundary.accountPositionsVerified === false &&
    boundary.accountBalancesVerified === false && boundary.exchangeLeverageVerified === false &&
    boundary.exchangeOrdersVerified === false && boundary.accountTradingNet === null &&
    boundary.availableBalance === null && boundary.marginUsed === null
}

function validLeverageDecision(decision, symbol, requireNullObservation) {
  return isObject(decision) && text(decision.symbol) && decision.symbol === symbol &&
    boolean(decision.allowNewRisk) && boolean(decision.allowReduce) &&
    boolean(decision.allowClose) && boolean(decision.exchangeQueryOk) &&
    boolean(decision.manualReviewRequired) && boolean(decision.matches) &&
    boolean(decision.requestedLeverageChange) && boolean(decision.riskActionAllowed) &&
    boolean(decision.strategyMayChangeLeverage) && finite(decision.expectedLeverage) &&
    positive(decision.expectedLeverage) && text(decision.checkpoint) &&
    text(decision.riskAction) && strings(decision.reasons) &&
    (requireNullObservation ? decision.observedLeverage === null : nullableNumber(decision.observedLeverage))
}

function validCachedLeverageCycle(cycle, symbol) {
  const decision = cycle?.decision
  return isObject(cycle) && cycle.instrument === requiredSymbols[symbols.indexOf(symbol)] &&
    cycle.expectedOfflineLeverage === 1 && cycle.exchangeQueryAvailable === false &&
    cycle.exchangeObservedLeverage === null &&
    isObject(decision) && decision.symbol === cycle.instrument &&
    decision.expectedLeverage === 1 && decision.allowNewRisk === false &&
    decision.allowReduce === true && decision.allowClose === true &&
    decision.consistentLeverage === false && strings(decision.reasons) &&
    decision.reasons.some(reason => reason.endsWith(':exchange_query_unavailable')) &&
    exact(decision.observedCheckpoints, checkpoints) && exact(decision.missingCheckpoints, []) &&
    Array.isArray(decision.decisions) && decision.decisions.length === 5 &&
    exact(decision.decisions.map(item => item?.checkpoint), checkpoints) &&
    decision.decisions.every(item =>
      validLeverageDecision(item, cycle.instrument, true) &&
      item.exchangeQueryOk === false && item.matches === false &&
      item.allowNewRisk === false && item.allowReduce === true && item.allowClose === true &&
      item.manualReviewRequired === true && item.requestedLeverageChange === false &&
      item.strategyMayChangeLeverage === false && item.riskActionAllowed === false &&
      item.reasons.includes('exchange_query_unavailable'))
}

function validQ35(section) {
  if (!isObject(section) || section.status !== 'blocked_pending_exchange_verification' ||
      !exact(section.requiredSymbols, requiredSymbols) ||
      !exact(section.requiredCheckpoints, checkpoints) ||
      section.checkpointCountPerSymbol !== 5 ||
      section.allCachedCyclesBlockNewRisk !== true ||
      section.crossSymbolAllowsNewRisk !== false ||
      section.reduceAndCloseAlwaysAllowed !== true ||
      !exact(section.missingCheckpoints, []) || !exact(section.missingBySymbol, []) ||
      !exact(section.mixedCheckpoints, []) ||
      !isObject(section.cachedCycles) ||
      !sameSet(Object.keys(section.cachedCycles), symbols) ||
      !symbols.every(symbol => validCachedLeverageCycle(section.cachedCycles[symbol], symbol))) return false
  const cross = section.crossSymbolCycle
  const crossCombinations = new Set(cross?.decisions?.map(item =>
    `${item?.symbol}:${item?.checkpoint}`))
  const allCrossCombinations = requiredSymbols.every(symbol =>
    checkpoints.every(checkpoint => crossCombinations.has(`${symbol}:${checkpoint}`)))
  if (!isObject(cross) || cross.allowNewRisk !== false || cross.allowReduce !== true ||
      cross.allowClose !== true || cross.manualReviewRequired !== true ||
      !exact(cross.requiredSymbols, requiredSymbols) ||
      !exact(cross.missingCheckpoints, []) || !exact(cross.missingBySymbol, []) ||
      !exact(cross.mixedCheckpoints, []) || !strings(cross.reasons) ||
      !Array.isArray(cross.symbolDecisions) || cross.symbolDecisions.length !== 4 ||
      !Array.isArray(cross.decisions) || cross.decisions.length !== 20 ||
      !allCrossCombinations || !cross.decisions.every(item =>
        validLeverageDecision(item, item?.symbol, true)) ||
      !exact(cross.symbolDecisions.map(item => item?.symbol), requiredSymbols) ||
      !cross.symbolDecisions.every(item => item.allowNewRisk === false &&
        item.consistentLeverage === false &&
        Array.isArray(item.decisions) && item.decisions.length === 5)) return false
  const cases = section.offlineFixtureChecks?.cases
  const fixtureKeys = [
    'matchingObservation', 'mismatchBlocksNewRisk', 'mismatchStillAllowsReduce',
    'queryUnavailableFailsClosed', 'strategyChangeForbidden',
  ]
  if (section.offlineFixtureChecks?.notLiveEvidence !== true ||
      !isObject(cases) || !sameSet(Object.keys(cases), fixtureKeys) ||
      !fixtureKeys.every(key => validLeverageDecision(cases[key], cases[key]?.symbol, false))) return false
  if (cases.matchingObservation.allowNewRisk !== true || cases.matchingObservation.matches !== true ||
      cases.mismatchBlocksNewRisk.allowNewRisk !== false ||
      cases.mismatchBlocksNewRisk.reasons.includes('leverage_mismatch') !== true ||
      cases.mismatchStillAllowsReduce.riskActionAllowed !== true ||
      cases.mismatchStillAllowsReduce.allowNewRisk !== false ||
      cases.queryUnavailableFailsClosed.allowNewRisk !== false ||
      cases.queryUnavailableFailsClosed.exchangeQueryOk !== false ||
      cases.strategyChangeForbidden.requestedLeverageChange !== true ||
      cases.strategyChangeForbidden.allowNewRisk !== false) return false
  const boundary = section.executionLedgerBoundary
  return isObject(boundary) && boundary.schemaVersion === 'v12.round4.execution-ledger.v2' &&
    boundary.newRiskAllowed === false && boundary.availableMargin === null &&
    exact(boundary.positions, []) && boundary.riskBlockers.includes('missing_exchange_snapshot') &&
    hash(boundary.stateDigest) && text(boundary.provenance) &&
    section.provenance?.exchangeQueryPerformed === false && section.provenance?.offline === true
}

function validBidirectionalDecision(decision, allowed, selectedAction) {
  return isObject(decision) && boolean(decision.duplicateOrIndependentThesis) &&
    boolean(decision.holdBothAllowed) && decision.holdBothAllowed === allowed &&
    decision.selectedAction === selectedAction && strings(decision.reasons) &&
    ['candidateNetUsdt', 'closeExistingNetUsdt', 'existingNetIfHeldUsdt', 'holdBothNetUsdt',
      'holdBothVsCloseUsdt', 'holdBothVsReduceUsdt', 'incrementalHoldBothCostUsdt',
      'reduceExistingNetUsdt'].every(key => finite(decision[key]))
}

function validBidirectionalRequest(request, verified) {
  return isObject(request) && text(request.symbol) && tradeSide(request.candidateSide) &&
    tradeSide(request.existingSide) && positive(request.reduceExistingFraction) &&
    request.reduceExistingFraction <= 1 && positiveCount(request.candidateSampleSize) &&
    positiveCount(request.existingSampleSize) && text(request.candidateEvidenceId) &&
    text(request.existingEvidenceId) && text(request.candidateSignalId) &&
    text(request.existingSignalId) && text(request.candidateInstanceId) &&
    text(request.existingInstanceId) && text(request.candidateMechanism) &&
    text(request.existingMechanism) && request.candidateEvidenceVerified === verified &&
    request.existingEvidenceVerified === verified && boolean(request.candidateEvidenceIndependent) &&
    boolean(request.sharedBudgetOk) && request.sharedBudgetOk === verified &&
    ['candidateEntryExitCostUsdt', 'candidateExpectedGrossPnlUsdt',
      'candidateIncrementalHoldingCostUsdt', 'existingCloseCostUsdt',
      'existingMarkToMarketPnlUsdt', 'existingReduceCostUsdt',
      'existingRemainingExitCostUsdt', 'existingRemainingExpectedPnlUsdt']
      .every(key => finite(request[key]))
}

function validReconciliation(item, positionRevision) {
  return isObject(item) && item.reconciled === true && count(item.ledgerRevision) &&
    count(item.boundLedgerRevision) && count(item.reconciledPositionRevision) &&
    item.reconciledPositionRevision === positionRevision && allTrue(item.complete) &&
    sameSet(Object.keys(item.complete), ['balance', 'leverage', 'orders', 'positions']) &&
    exact(item.blockers, []) && exact(item.manualBlockers, []) &&
    exact(item.orderDifferences, [])
}

function validLocalPosition(position, side, strategyId) {
  return isObject(position) && position.symbol === 'BTC' && position.side === side &&
    position.strategyId === strategyId && positive(position.quantity) &&
    positive(position.avgEntryPrice) && positive(position.markPrice) &&
    position.marginUsed === null && position.ownerType === 'strategy' &&
    position.source === 'local_fill' && text(position.positionKey) && iso(position.updatedAt)
}

function validQ36(section) {
  const cached = section?.cachedScenario
  const fixture = section?.offlineFixture
  const ledger = section?.executionLedger
  if (!isObject(cached) || cached.holdBothAllowed !== false || cached.notLiveEvidence !== true ||
      !validBidirectionalRequest(cached.request, false) ||
      !validBidirectionalDecision(cached.decision, false, 'close_existing') ||
      cached.decision.duplicateOrIndependentThesis === true ||
      !containsAll(cached.decision.reasons, [
        'existing_expectancy_unverified', 'candidate_expectancy_unverified',
        'existing_expectancy_not_positive', 'shared_budget_unavailable',
      ])) return false
  if (!isObject(fixture) || fixture.notLiveEvidence !== true ||
      fixture.provenance !== 'deterministic_offline_fixture' ||
      !validBidirectionalRequest(fixture.request, true) ||
      !validBidirectionalDecision(fixture.decision, true, 'hold_both') ||
      fixture.decision.reasons.length !== 0 ||
      !validBidirectionalDecision(fixture.duplicateSignalDecision, false, 'reduce_existing') ||
      fixture.duplicateSignalDecision.reasons.includes('duplicate_signal') !== true) return false
  if (!isObject(ledger) || ledger.offlineOnly !== true || ledger.accountDataVerified !== false ||
      !isObject(ledger.hedgeMode) || !isObject(ledger.netMode)) return false
  const hedge = ledger.hedgeMode
  const net = ledger.netMode
  return hedge.availableMargin === 200 && hedge.newRiskAllowed === true &&
    exact(hedge.riskBlockers, []) && hash(hedge.stateDigest) &&
    Array.isArray(hedge.positions) && hedge.positions.length === 2 &&
    hedge.positions.some(item => validLocalPosition(item, 'long', 'fixture-long')) &&
    hedge.positions.some(item => validLocalPosition(item, 'short', 'fixture-short')) &&
    validReconciliation(hedge.initialReconciliation, 0) &&
    validReconciliation(hedge.postLongReconciliation, 1) &&
    validReconciliation(hedge.postBothReconciliation, 2) &&
    net.oppositeNewRiskBlocked === true && text(net.oppositeBlockedMessage) &&
    net.newRiskAllowed === true && exact(net.riskBlockers, []) && hash(net.stateDigest) &&
    Array.isArray(net.positions) && net.positions.length === 1 &&
    validLocalPosition(net.positions[0], 'long', 'fixture-long') &&
    validReconciliation(net.initialReconciliation, 0) &&
    validReconciliation(net.postLongReconciliation, 1) &&
    section.provenance?.offline === true && section.provenance?.exchangeOrdersSent === false
}

function validBatchPlan(plan) {
  return isObject(plan) && text(plan.planId) && text(plan.symbol) && tradeSide(plan.side) &&
    plan.maxBatches === 3 && positive(plan.totalRiskBudgetUsdt) &&
    positive(plan.roundTripCostRate) && Array.isArray(plan.batches) && plan.batches.length === 3 &&
    exact(plan.batches.map(item => item?.batchNumber), [1, 2, 3]) &&
    plan.batches.every(item => isObject(item) && positive(item.maxNotionalUsdt) &&
      positive(item.maxRiskUsdt))
}

function validBatchDecision(decision) {
  return isObject(decision) && text(decision.action) && boolean(decision.allowed) &&
    boolean(decision.averagingDown) && boolean(decision.stopWidened) &&
    finite(decision.incrementalRiskUsdt) && nonnegative(decision.planRiskRemainingUsdt) &&
    nonnegative(decision.plannedBatchRiskLimitUsdt) &&
    nonnegative(decision.recalculatedTotalRiskUsdt) && strings(decision.reasons) &&
    (decision.stateAfter === null || isObject(decision.stateAfter))
}

function validPositionState(state) {
  return isObject(state) && text(state.planId) && text(state.symbol) && tradeSide(state.side) &&
    positive(state.quantity) && positive(state.averageEntryPrice) && positive(state.stopPrice) &&
    nonnegative(state.plannedRiskUsdt) && nonnegative(state.realizedPnlUsdt) &&
    positive(state.roundTripCostRate) && count(state.batchesFilled) &&
    state.batchesFilled >= 1 && state.batchesFilled <= 3 && state.closed === false &&
    strings(state.usedEvidenceIds) && state.usedEvidenceIds.length === state.batchesFilled
}

function validQ37(section) {
  const cached = section?.cachedMarketPlan
  const fixture = section?.offlineFixtureFlow
  if (!isObject(cached) || cached.notLiveEvidence !== true ||
      cached.provenance !== 'cached_4h_bars_and_contract_metadata' ||
      !validBatchPlan(cached.plan) || !validBatchDecision(cached.decision) ||
      cached.decision.allowed !== false || cached.decision.action !== 'rejected' ||
      cached.decision.stateAfter !== null ||
      !containsAll(cached.decision.reasons, ['unverified_evidence']) ||
      !isObject(cached.request) || cached.request.evidenceVerified !== false ||
      !positive(cached.request.fillPrice) || !positive(cached.request.markPrice) ||
      !positive(cached.request.quantity) || !positive(cached.request.stopPrice) ||
      !exact(cached.windowCloses.map(value => Number.isFinite(value)), [true, true, true]) ||
      !exact(cached.windowTimestamps.map(timestamp), [true, true, true])) return false
  if (!isObject(fixture) || fixture.notLiveEvidence !== true ||
      fixture.provenance !== 'deterministic_offline_fixture' ||
      !validBatchPlan(fixture.plan) || !Array.isArray(fixture.entries) ||
      fixture.entries.length !== 3 ||
      !exact(fixture.entries.map(item => item?.decision?.action), ['entry', 'add', 'add']) ||
      !fixture.entries.every(item => isObject(item.request) && item.request.evidenceVerified === true &&
        positive(item.request.fillPrice) && positive(item.request.markPrice) &&
        positive(item.request.quantity) && positive(item.request.stopPrice) &&
        validBatchDecision(item.decision) && item.decision.allowed === true &&
        item.decision.averagingDown === false && item.decision.stopWidened === false &&
        validPositionState(item.decision.stateAfter))) return false
  const partial = fixture.partialTakeProfit
  const derisk = fixture.derisk
  const close = fixture.close
  const fourth = fixture.guardCases?.fourthBatch
  const averagingDown = fixture.guardCases?.averagingDown
  return isObject(partial) && partial.allowed === true &&
    partial.action === 'partial_take_profit' && positive(partial.closedFraction) &&
    partial.closedFraction < 1 && positive(partial.closedQuantity) &&
    positive(partial.remainingQuantity) &&
    partial.remainingQuantity < fixture.entries[2].decision.stateAfter.quantity &&
    [partial.entryCostAllocatedUsdt, partial.exitCostUsdt, partial.grossRealizedPnlUsdt,
      partial.netRealizedPnlUsdt].every(finite) &&
    validPositionState(partial.stateAfter) &&
    isObject(derisk) && derisk.allowed === true && derisk.action === 'derisk' &&
    positive(derisk.closedFraction) && positive(derisk.remainingQuantity) &&
    validPositionState(derisk.stateAfter) &&
    isObject(close) && close.allowed === true && close.action === 'close' &&
    close.closedFraction === 1 && close.remainingQuantity === 0 &&
    isObject(close.stateAfter) && close.stateAfter.closed === true &&
    close.stateAfter.quantity === 0 && close.stateAfter.plannedRiskUsdt === 0 &&
    close.stateAfter.batchesFilled === 3 &&
    validBatchDecision(fourth) && fourth.allowed === false &&
    containsAll(fourth.reasons, ['maximum_three_batches', 'batch_exceeds_plan', 'batch_not_predeclared']) &&
    validBatchDecision(averagingDown) && averagingDown.allowed === false &&
    averagingDown.averagingDown === true && averagingDown.stopWidened === true &&
    containsAll(averagingDown.reasons, [
      'averaging_down_forbidden', 'loss_doubling_forbidden', 'stop_widened',
    ]) &&
    section.provenance?.offline === true && section.provenance?.exchangeFillsUsed === false
}

function validSizingInput(input, symbol) {
  return isObject(input) && input.symbol === symbol && finite(input.side) &&
    [1, -1].includes(input.side) &&
    ['account_equity_usdt', 'allowed_loss_usdt', 'available_margin_usdt', 'contract_unit',
      'existing_gross_exposure_usdt', 'exposure_cap_usdt', 'gap_move_rate', 'leverage',
      'lot', 'max_depth_participation', 'minimum', 'minimum_cash_buffer_usdt', 'price',
      'round_trip_cost_rate', 'stop_rate', 'top_level_depth_notional_usdt']
      .every(key => finite(input[key])) &&
    input.account_equity_usdt === 200 && input.allowed_loss_usdt === 1 &&
    input.minimum_cash_buffer_usdt === 60 && input.exposure_cap_usdt === 200 &&
    input.leverage === 1
}

function validSizingDecision(decision, input, approved) {
  return isObject(decision) && decision.approved === approved &&
    nonnegative(decision.approvedContracts) && nonnegative(decision.approvedNotionalUsdt) &&
    nonnegative(decision.cashBufferRemainingUsdt) && nonnegative(decision.exposureAfterUsdt) &&
    nonnegative(decision.gapStressLossUsdt) && decision.formula ===
      'notional = allowedLoss / (stopRate + roundTripCostRate)' &&
    near(decision.formulaRequestedNotionalUsdt,
      input.allowed_loss_usdt / (input.stop_rate + input.round_trip_cost_rate)) &&
    finite(decision.lotValueUsdt) && finite(decision.marginUsedUsdt) &&
    finite(decision.minimumNotionalUsdt) && finite(decision.plannedStopRiskUsdt) &&
    finite(decision.rawContracts) && nonnegative(decision.roundingWasteUsdt) &&
    finite(decision.unitValueUsdt) && strings(decision.bindingConstraints) &&
    strings(decision.reasons) && pairs(decision.constraintCapsUsdt)
}

function validQ38(section) {
  if (section?.formula !== 'notional = allowedLoss / (stopRate + roundTripCostRate)' ||
      section.provenance?.exchangeMarginQueried !== false || section.provenance?.offline !== true) return false
  const cached = section.cachedFailClosed
  const fixture = section.offlineFixture
  if (!isObject(cached) || cached.allRejected !== true || cached.notLiveEvidence !== true ||
      !isObject(cached.products) || !sameSet(Object.keys(cached.products), symbols) ||
      !symbols.every(symbol => {
        const product = cached.products[symbol]
        const unknown = product?.unknownExchangeFields
        const decision = product?.decision
        return isObject(product) && validSizingInput(product.input, symbol) &&
          product.input.available_margin_usdt === 0 && product.input.top_level_depth_notional_usdt > 0 &&
          isObject(product.failClosedPlaceholders) &&
          product.failClosedPlaceholders.availableMarginUsdt === 0 &&
          positive(product.failClosedPlaceholders.topLevelDepthNotionalUsdt) &&
          isObject(unknown) &&
          sameSet(Object.keys(unknown), [
            'actualExchangeLeverage', 'availableMarginUsdt', 'topLevelDepthNotionalUsdt',
          ]) && Object.values(unknown).every(value => value === null) &&
          validSizingDecision(decision, product.input, false) &&
          decision.approvedContracts === 0 && decision.approvedNotionalUsdt === 0 &&
          containsAll(decision.bindingConstraints, ['availableMargin', 'liquidityDepth']) &&
          decision.reasons.includes('below_minimum_order')
      })) return false
  if (!isObject(fixture) || fixture.notLiveEvidence !== true ||
      fixture.provenance !== 'deterministic_offline_fixture' ||
      !isObject(fixture.assumptions) || fixture.assumptions.availableMarginUsdt !== 200 ||
      fixture.assumptions.topLevelDepthNotionalUsdt !== 300 ||
      fixture.assumptions.gapMoveRate !== 'two_times_cached_stop_rate' ||
      !isObject(fixture.products) || !sameSet(Object.keys(fixture.products), symbols)) return false
  return symbols.every(symbol => {
    const product = fixture.products[symbol]
    const decision = product?.decision
    return isObject(product) && validSizingInput(product.input, symbol) &&
      product.input.available_margin_usdt === 200 &&
      product.input.top_level_depth_notional_usdt === 300 &&
      validSizingDecision(decision, product.input, true) &&
      decision.reasons.length === 0 && decision.approvedContracts > 0 &&
      decision.approvedNotionalUsdt > 0 && decision.plannedStopRiskUsdt <= 1 + 1e-9 &&
      decision.gapStressLossUsdt <= 1 + 1e-9 && decision.exposureAfterUsdt <= 200 + 1e-9 &&
      containsAll(decision.bindingConstraints, ['gapStress'])
  })
}

function validRiskScenario(scenario, fraction, budget, countSignals, initialCapital) {
  return isObject(scenario) && near(scenario.riskFraction, fraction) &&
    near(scenario.riskBudgetUsdt, budget) && count(scenario.tradesTaken) &&
    count(scenario.tradesSkipped) && scenario.tradesTaken + scenario.tradesSkipped === countSignals &&
    finite(scenario.finalEquityUsdt) && near(scenario.finalEquityUsdt,
      initialCapital + scenario.totalNetPnlUsdt, 1e-8) &&
    nonnegative(scenario.maxDrawdownUsdt) && nonnegative(scenario.maxDrawdownPct) &&
    nonnegative(scenario.directCostUsdt) && finite(scenario.fundingCostUsdt) &&
    finite(scenario.grossPnlUsdt) && hash(scenario.tradeResultDigest) &&
    isObject(scenario.skipReasons)
}

function validQ39(section) {
  const fractions = [0.0025, 0.005, 0.0075, 0.01]
  const budgets = [0.5, 1, 1.5, 2]
  if (!exact(section?.riskFractions, fractions) || !exact(section?.riskBudgetsUsdt, budgets) ||
      section.initialCapitalUsdt !== 200 || section.baselineRiskFraction !== 0.005 ||
      section.grossCapUsdt !== 200 || !hash(section.comparisonDigest) ||
      !text(section.formula) || section.source !== 'cached 4H bars, funding, and contract metadata' ||
      section.provenance?.offline !== true || section.provenance?.notLiveEvidence !== true ||
      !positiveCount(section.sameSignalCount) || section.sameSignalCount < 100 ||
      !Array.isArray(section.sameSignals) || section.sameSignals.length !== section.sameSignalCount ||
      new Set(section.sameSignals).size !== section.sameSignals.length ||
      !strings(section.sameSignals) ||
      !Array.isArray(section.scenarios) || section.scenarios.length !== 4 ||
      !section.scenarios.every((scenario, index) =>
        validRiskScenario(scenario, fractions[index], budgets[index],
          section.sameSignalCount, section.initialCapitalUsdt))) return false
  const summary = section.signalSummary
  if (!isObject(summary) || summary.entryCount !== section.sameSignalCount ||
      !isObject(summary.bySide) || summary.bySide.long + summary.bySide.short !== summary.entryCount ||
      !isObject(summary.bySymbol) || !sameSet(Object.keys(summary.bySymbol), symbols) ||
      Object.values(summary.bySymbol).reduce((total, value) => total + value, 0) !== summary.entryCount ||
      !iso(summary.firstEntryUtc) || !iso(summary.lastEntryUtc) ||
      !Array.isArray(summary.samples) || summary.samples.length !== 4 ||
      !summary.samples.every(sample => isObject(sample) && text(sample.signalId) &&
        tradeSide(sample.side) && positive(sample.entryPrice) && positive(sample.exitPrice) &&
        positive(sample.stopRate) && positive(sample.roundTripCostRate) &&
        nonnegative(sample.fundingCostRate) && positive(sample.contractUnit) &&
        positive(sample.lot) && positive(sample.minimum))) return false
  const netDeltas = new Map(section.netDeltaVsBaselineUsdt)
  const drawdownDeltas = new Map(section.drawdownDeltaVsBaselineUsdt)
  return pairs(section.netDeltaVsBaselineUsdt) && section.netDeltaVsBaselineUsdt.length === 4 &&
    pairs(section.drawdownDeltaVsBaselineUsdt) && section.drawdownDeltaVsBaselineUsdt.length === 4 &&
    fractions.every((fraction, index) => near(netDeltas.get(fraction),
      section.scenarios[index].totalNetPnlUsdt - section.scenarios[1].totalNetPnlUsdt, 1e-8) &&
      near(drawdownDeltas.get(fraction),
        section.scenarios[index].maxDrawdownUsdt - section.scenarios[1].maxDrawdownUsdt, 1e-8))
}

function validPortfolioMetrics(metrics) {
  return isObject(metrics) && metrics.capitalUsdt === 200 &&
    ['absoluteNetExposureUsdt', 'availableCashBufferPct', 'availableCashBufferUsdt',
      'grossExposureUsdt', 'grossMarginUsedUsdt', 'longExposureUsdt',
      'shortExposureUsdt', 'signedNetExposureUsdt', 'totalPlannedRiskUsdt']
      .every(key => finite(metrics[key])) &&
    nonnegative(metrics.absoluteNetExposureUsdt) && nonnegative(metrics.grossExposureUsdt) &&
    nonnegative(metrics.longExposureUsdt) && nonnegative(metrics.shortExposureUsdt) &&
    pairs(metrics.correlatedGroupRiskUsdt) && pairs(metrics.productRiskUsdt)
}

function validPortfolioEvaluation(evaluation) {
  return isObject(evaluation) && boolean(evaluation.valid) &&
    validPortfolioMetrics(evaluation.metrics) && pairs(evaluation.headroomUsdt) &&
    Array.isArray(evaluation.violations) &&
    evaluation.violations.every(item => isObject(item) && text(item.code) &&
      text(item.subject) && finite(item.limit) && finite(item.observed)) &&
    evaluation.valid === (evaluation.violations.length === 0)
}

function violationCodes(evaluation) {
  return evaluation.violations.map(item => item.code)
}

function validQ40(section) {
  const policy = section?.policy
  if (!isObject(policy) || policy.capitalUsdt !== 200 || policy.tradeRiskUsdt !== 1 ||
      policy.totalRiskUsdt !== 4 || policy.productRiskUsdt !== 2 ||
      policy.correlatedGroupRiskUsdt !== 2 || policy.grossExposureUsdt !== 200 ||
      policy.minimumCashBufferUsdt !== 60 || policy.netExposureUsdt !== null ||
      !Array.isArray(policy.correlationGroups) || policy.correlationGroups.length !== 1 ||
      !exact(policy.correlationGroups[0], ['QQQ', 'SPY']) ||
      section.provenance?.actualAccountPortfolio !== null || section.provenance?.offline !== true) return false
  const half = section.cachedHalfRiskPortfolio
  const base = section.cachedBaseRiskAllFour
  const stricter = section.cachedStricter140Portfolio
  const probe = section.cachedAdmissionProbe
  if (!isObject(half) || !validPortfolioEvaluation(half.evaluation) || half.evaluation.valid !== true ||
      half.evaluation.metrics.availableCashBufferUsdt < 60 ||
      !Array.isArray(half.positions) || half.positions.length !== 4 ||
      !isObject(base) || !validPortfolioEvaluation(base.evaluation) ||
      base.evaluation.valid !== false || !exact(violationCodes(base.evaluation), ['cash_buffer']) ||
      !Array.isArray(base.positions) || base.positions.length !== 4 ||
      !isObject(stricter) || !validPortfolioEvaluation(stricter.evaluation) ||
      stricter.evaluation.valid !== true || stricter.limits?.grossExposureUsdt !== 140 ||
      !isObject(probe) || probe.notLiveEvidence !== true ||
      probe.decision?.allowed !== false || probe.decision?.before?.valid !== true ||
      probe.decision?.after?.valid !== false ||
      !exact(violationCodes(probe.decision.after), ['cash_buffer']) ||
      !containsAll(probe.decision.bindingConstraints, ['cash_buffer']) ||
      !containsAll(probe.decision.reasons, ['cash_buffer'])) return false
  const cases = section.offlineBoundaryFixtures?.cases
  const expected = {
    gross200AtLeverage1CashBufferViolation: ['cash_buffer'],
    gross200AtLeverage2Valid: [],
    correlatedGroupExceeded: ['correlated_group_risk'],
    productRiskExceeded: ['product_risk'],
    totalRiskExceeded: ['total_risk'],
    tradeRiskExceeded: ['trade_risk'],
    optionalNetLimitExceeded: ['net_exposure'],
  }
  if (section.offlineBoundaryFixtures?.notLiveEvidence !== true ||
      !isObject(cases) || !sameSet(Object.keys(cases), Object.keys(expected))) return false
  return Object.entries(expected).every(([name, codes]) =>
    validPortfolioEvaluation(cases[name]) && cases[name].valid === (codes.length === 0) &&
    exact(violationCodes(cases[name]), codes)) &&
    section.limitsNotes?.atOneTimesLeverageBufferImpliesGrossCapUsdt === 140 &&
    section.limitsNotes?.grossExposureUsdt === 200 &&
    section.limitsNotes?.minimumCashBufferFraction === 0.3 &&
    section.limitsNotes?.minimumCashBufferUsdt === 60 &&
    section.limitsNotes?.round3StricterGrossCapUsdt === 140
}

function validCircuitDecision(decision) {
  return isObject(decision) && circuitLevels.includes(decision.level) &&
    boolean(decision.allowNewRisk) && boolean(decision.allowReduce) &&
    boolean(decision.allowClose) && boolean(decision.allowHold) &&
    boolean(decision.reduceOnlyMode) && boolean(decision.manualReviewRequired) &&
    boolean(decision.manualResetRequired) && boolean(decision.latched) &&
    boolean(decision.transitioned) && boolean(decision.manualResetPerformed) &&
    finite(decision.riskMultiplier) && decision.riskMultiplier > 0 &&
    nonnegative(decision.dailyLossPct) && nonnegative(decision.weeklyLossPct) &&
    nonnegative(decision.drawdownPct) && strings(decision.reasons) &&
    (decision.previousLevel === null || circuitLevels.includes(decision.previousLevel))
}

function validQ41(section) {
  const thresholds = section?.thresholds
  const curve = section?.cachedHypotheticalEquityCurve
  if (!isObject(thresholds) || thresholds.dailyLossPausePct !== 1.5 ||
      thresholds.weeklyLossPausePct !== 3 || thresholds.drawdownRiskReductionPct !== 5 ||
      thresholds.drawdownOpenHaltPct !== 8 || thresholds.drawdownProtectPct !== 10 ||
      thresholds.riskReductionMultiplier !== 0.5 ||
      !sameSet(thresholds.operationalFaults, operationalFaults) ||
      !sameSet(thresholds.severeOperationalFaults, severeFaults) ||
      !isObject(curve) || curve.notLiveAccountEquity !== true ||
      curve.circuitBreakersAppliedToCurve !== false || curve.equityDepleted !== false ||
      curve.evaluatedPoints !== 176 || curve.maxDrawdownPct < 10 ||
      curve.previousEndLevel !== 'protected' || !text(curve.note) ||
      !isObject(curve.levelCounts) || !sameSet(Object.keys(curve.levelCounts), circuitLevels) ||
      Object.values(curve.levelCounts).reduce((total, value) => total + value, 0) !== 176 ||
      !Array.isArray(curve.transitions) || curve.transitions.length !== 10 ||
      !curve.transitions.every(item => isObject(item) && iso(item.at) &&
        positive(item.equityUsdt) && circuitLevels.includes(item.level) && strings(item.reasons)) ||
      !curve.transitions.some(item => item.level === 'protected')) return false
  const thresholdCases = section.offlineThresholdFixtures?.cases
  const expectedThresholds = {
    normal: ['normal', true, 1],
    drawdown5RiskReduced: ['risk_reduced', true, 0.5],
    dailyLoss1_5Paused: ['daily_paused', false, 1],
    weeklyLoss3Paused: ['weekly_paused', false, 1],
    drawdown8OpenHalted: ['open_halted', false, 0.5],
    drawdown10Protected: ['protected', false, 0.5],
  }
  if (section.offlineThresholdFixtures?.notLiveEvidence !== true ||
      !isObject(thresholdCases) ||
      !sameSet(Object.keys(thresholdCases), Object.keys(expectedThresholds)) ||
      !Object.entries(expectedThresholds).every(([name, expected]) => {
        const decision = thresholdCases[name]
        return validCircuitDecision(decision) && decision.level === expected[0] &&
          decision.allowNewRisk === expected[1] && decision.riskMultiplier === expected[2] &&
          decision.allowReduce === true && decision.allowClose === true
      })) return false
  const faultCases = section.offlineOperationalFaultFixtures?.cases
  if (section.offlineOperationalFaultFixtures?.notLiveEvidence !== true ||
      !isObject(faultCases) || !sameSet(Object.keys(faultCases), operationalFaults) ||
      !operationalFaults.every(name => {
        const decision = faultCases[name]
        return validCircuitDecision(decision) && decision.level === 'protected' &&
          decision.allowNewRisk === false && decision.reduceOnlyMode === true &&
          decision.manualReviewRequired === true &&
          decision.reasons.includes(`operational_fault:${name}`)
      })) return false
  const latch = section.offlineLatchFixtures
  return latch?.notLiveEvidence === true &&
    validCircuitDecision(latch.stillLatchedWithoutManualReset) &&
    latch.stillLatchedWithoutManualReset.latched === true &&
    latch.stillLatchedWithoutManualReset.allowNewRisk === false &&
    validCircuitDecision(latch.manuallyResetOfflineFixture) &&
    latch.manuallyResetOfflineFixture.manualResetPerformed === true &&
    latch.manuallyResetOfflineFixture.latched === false &&
    latch.manuallyResetOfflineFixture.level === 'risk_reduced' &&
    section.provenance?.manualResetPerformedOnRealAccount === false &&
    section.provenance?.offline === true
}

function validExitTrade(trade) {
  return isObject(trade) && text(trade.tradeId) && count(trade.barsHeld) && trade.barsHeld > 0 &&
    positive(trade.fillCount) && positive(trade.exitPrice) && positive(trade.finalStopPrice) &&
    timestamp(trade.exitTime) && text(trade.exitReason) && trade.stopWidened === false &&
    trade.stopWideningBlockedCount >= 0 && count(trade.stopWideningBlockedCount) &&
    nonnegative(trade.entryCostUsdt) && nonnegative(trade.exitCostUsdt) &&
    finite(trade.fundingCostUsdt) && finite(trade.grossPnlUsdt) &&
    finite(trade.netPnlUsdt) && finite(trade.netReturnPct) &&
    near(trade.netPnlUsdt, trade.grossPnlUsdt - trade.entryCostUsdt -
      trade.exitCostUsdt - trade.fundingCostUsdt, 1e-6)
}

function validExitVariant(variant, tradeCount) {
  if (!isObject(variant) || variant.tradeCount !== tradeCount ||
      variant.stopWidened !== false || !count(variant.stopWideningBlockedCount) ||
      !count(variant.tradeCountWithMultipleFills) ||
      variant.tradeCountWithMultipleFills > tradeCount ||
      !['deltaVsFixedStopPct', 'deltaVsFixedStopUsdt', 'entryCostUsdt', 'exitCostUsdt',
        'fundingCostUsdt', 'grossPnlUsdt', 'netPnlUsdt', 'netReturnPct']
        .every(key => finite(variant[key])) ||
      !isObject(variant.exitReasons) ||
      Object.values(variant.exitReasons).some(value => !count(value)) ||
      Object.values(variant.exitReasons).reduce((total, value) => total + value, 0) !== tradeCount ||
      !Array.isArray(variant.trades) || variant.trades.length !== tradeCount ||
      !variant.trades.every(validExitTrade) ||
      new Set(variant.trades.map(item => item.tradeId)).size !== tradeCount) return false
  return near(variant.entryCostUsdt, variant.trades.reduce((sum, item) => sum + item.entryCostUsdt, 0), 1e-6) &&
    near(variant.exitCostUsdt, variant.trades.reduce((sum, item) => sum + item.exitCostUsdt, 0), 1e-6) &&
    near(variant.grossPnlUsdt, variant.trades.reduce((sum, item) => sum + item.grossPnlUsdt, 0), 1e-6) &&
    near(variant.netPnlUsdt, variant.trades.reduce((sum, item) => sum + item.netPnlUsdt, 0), 1e-6)
}

function validQ42(section) {
  const input = section?.inputSummary
  if (!exact(section?.families, exitFamilies) || section.baselineFamily !== 'fixed_stop' ||
      section.sameEntries !== true || section.sameSizing !== true ||
      section.sameCostModel !== true || section.sameFundingSchedule !== true ||
      !hash(section.comparisonDigest) ||
      section.provenance?.offline !== true || section.provenance?.notLiveEvidence !== true ||
      !isObject(input) || input.tradeCount !== 16 || input.costPolicyPerSide !== 0.0014 ||
      !text(input.entryRule) || !text(input.fundingSource) ||
      !isObject(input.bySide) || !positiveCount(input.bySide.long) ||
      !positiveCount(input.bySide.short) || input.bySide.long + input.bySide.short !== 16 ||
      !Array.isArray(input.entryTimes) || input.entryTimes.length !== 16 ||
      !input.entryTimes.every(timestamp) ||
      !isObject(section.variants) || !sameSet(Object.keys(section.variants), exitFamilies) ||
      !exitFamilies.every(family => validExitVariant(section.variants[family], 16))) return false
  const variants = section.variants
  const baseline = variants.fixed_stop
  return variants.partial_take_profit.tradeCountWithMultipleFills > 0 &&
    (variants.support_resistance_failure.exitReasons.support_failure > 0 ||
      variants.support_resistance_failure.exitReasons.resistance_failure > 0) &&
    Object.keys(variants.time_exit.exitReasons).length === 1 &&
    variants.time_exit.exitReasons.time_exit === 16 &&
    variants.signal_decay.exitReasons.signal_decay > 0 &&
    Object.keys(baseline.exitReasons).length === 1 && baseline.exitReasons.end_of_data === 16 &&
    exitFamilies.every(family => near(variants[family].deltaVsFixedStopUsdt,
      variants[family].netPnlUsdt - baseline.netPnlUsdt, 1e-6))
}

function validOpportunity(opportunity) {
  return isObject(opportunity) && text(opportunity.opportunityId) &&
    text(opportunity.instanceId) && text(opportunity.signalId) &&
    text(opportunity.strategyId) && text(opportunity.evidenceId) &&
    text(opportunity.marketRegime) && symbols.includes(opportunity.symbol) &&
    tradeSide(opportunity.side) && boolean(opportunity.dataFresh) &&
    boolean(opportunity.evidenceVerified) && boolean(opportunity.executable) &&
    opportunity.oppositeIndependentEvidence === null &&
    finite(opportunity.correlation) && Math.abs(opportunity.correlation) <= 1 &&
    positive(opportunity.holdingHours) && positive(opportunity.leverage) &&
    nonnegative(opportunity.liquidity) && finite(opportunity.regimeFit) &&
    nonnegative(opportunity.reliability) && positive(opportunity.notionalUsdt) &&
    positive(opportunity.plannedRiskUsdt) && finite(opportunity.expectedNetUsdt) &&
    nonnegative(opportunity.estimatedExecutionCostUsdt) &&
    nonnegative(opportunity.uncertaintyUsdt)
}

function validQueueRecord(record) {
  return isObject(record) && text(record.opportunityId) && text(record.signalId) &&
    text(record.strategyId) && text(record.status) &&
    (record.rank === null || positiveCount(record.rank)) &&
    strings(record.bindingConstraints) && strings(record.reasons) &&
    strings(record.competingSelectedIds) && strings(record.displacedBy) &&
    finite(record.incrementalAccountValueUsdt) &&
    finite(record.riskAdjustedExpectedNetUsdt) && finite(record.round3Score) &&
    (record.position === null || isObject(record.position))
}

function validQ43(section) {
  const cached = section?.cachedCandidates
  const fixture = section?.offlineFixture
  if (cached?.currentRegime !== null ||
      cached?.currentRegimeAuthority !== 'unavailable_from_cached_frames' ||
      cached?.selectedCount !== 0 || cached?.rejectedCount !== 8 ||
      cached?.provenance !== 'round_three_cached_candidates_fail_closed' ||
      cached?.notLiveEvidence !== true ||
      !Array.isArray(cached?.opportunities) || cached.opportunities.length !== 8 ||
      !cached.opportunities.every(item => validOpportunity(item) &&
        item.executable === false && item.evidenceVerified === false && item.dataFresh === false) ||
      !isObject(cached.decision) || cached.decision.currentRegime !== null ||
      !exact(cached.decision.selected, []) || !exact(cached.decision.displaced, []) ||
      !text(cached.decision.rankingFormula) || !text(cached.decision.valueFormula) ||
      !validPortfolioEvaluation(cached.decision.finalPortfolio) ||
      cached.decision.finalPortfolio.metrics.grossExposureUsdt !== 0 ||
      !Array.isArray(cached.decision.rejected) || cached.decision.rejected.length !== 8 ||
      !cached.decision.rejected.every(record => validQueueRecord(record) &&
        record.status === 'rejected' && record.rank === null && record.position === null &&
        containsAll(record.reasons, [
          'not_executable', 'data_not_fresh', 'evidence_unverified', 'current_regime_unknown',
        ]))) return false
  const decision = fixture?.decision
  return fixture?.notLiveEvidence === true &&
    fixture?.provenance === 'deterministic_offline_fixture' &&
    fixture.currentRegime === 'trend' &&
    Array.isArray(fixture.opportunities) && fixture.opportunities.length === 3 &&
    fixture.opportunities.every(validOpportunity) &&
    isObject(decision) && decision.currentRegime === 'trend' &&
    text(decision.rankingFormula) && text(decision.valueFormula) &&
    validPortfolioEvaluation(decision.finalPortfolio) && decision.finalPortfolio.valid === true &&
    Array.isArray(decision.selected) && decision.selected.length === 1 &&
    decision.selected[0]?.opportunityId === 'fixture-high' &&
    validQueueRecord(decision.selected[0]) && isObject(decision.selected[0].position) &&
    Array.isArray(decision.displaced) && decision.displaced.length === 1 &&
    decision.displaced[0]?.opportunityId === 'fixture-low' &&
    validQueueRecord(decision.displaced[0]) &&
    containsAll(decision.displaced[0].reasons, ['cash_buffer']) &&
    Array.isArray(decision.rejected) && decision.rejected.length === 1 &&
    decision.rejected[0]?.opportunityId === 'fixture-unverified' &&
    validQueueRecord(decision.rejected[0]) &&
    containsAll(decision.rejected[0].reasons, ['not_executable']) &&
    section.provenance?.offline === true && section.provenance?.ordersSent === false
}

function validQ44(section) {
  const assessment = section?.cachedEvidenceAssessment
  const expectedStageChecks = {
    L0: ['economicMechanism', 'testableRule'],
    L1: ['dataQuality', 'costAdjustedBacktest', 'benchmark'],
    L2: [
      'rollingOutOfSample', 'costStress', 'parameterStability', 'regimes', 'removeBest',
      'doubleCost', 'monthlyConcentration', 'annualConcentration', 'capital200Applicability',
      'independentSamples', 'multiplicitySelectionBias',
    ],
    L3: ['newLiveMarketSignals', 'observedAfterFreeze'],
    L4: ['exchangeSimulatedFills', 'returnsReconciled'],
    L5: ['fullEvidenceReviewed', 'humanApproved'],
  }
  if (section?.requestedStage !== 'L5' || section.highestStage !== null ||
      section.approved !== false || section.formalEvidencePresent !== false ||
      section.roundThreePromotion !== false || !exact(section.roundThreePromotedCandidates, []) ||
      !exact(section.requiredStages, promotionStages) || !exact(section.reviewGates, reviewGates) ||
      !isObject(section.stageChecks) || !sameSet(Object.keys(section.stageChecks), promotionStages) ||
      !promotionStages.every(stage => exact(section.stageChecks[stage], expectedStageChecks[stage]))) return false
  if (!isObject(assessment) || assessment.approvedForRequestedStage !== false ||
      assessment.datesOrdered !== false || assessment.highestRank !== -1 ||
      assessment.highestStage !== null || assessment.l5HumanApprovalPresent !== false ||
      assessment.nonSkippable !== true || assessment.proofHashesVerified !== false ||
      assessment.requestedStage !== 'L5' || assessment.skippedEvidenceDetected !== false ||
      assessment.tenReviewGatesPassed !== false || !strings(assessment.invalidEvidenceReasons) ||
      !Array.isArray(assessment.reviewGates) || assessment.reviewGates.length !== 10 ||
      !sameSet(assessment.reviewGates.map(gate => gate?.gateId), reviewGates) ||
      !assessment.reviewGates.every(gate => isObject(gate) && text(gate.gateId) &&
        text(gate.stage) && gate.passed === false && strings(gate.reasons) &&
        exact(gate.evidenceIds, [])) ||
      !Array.isArray(assessment.stages) || assessment.stages.length !== 6 ||
      !exact(assessment.stages.map(item => item?.stage), promotionStages) ||
      !assessment.stages.every(stage => isObject(stage) && stage.passed === false &&
        stage.evidencePresent === false && stage.evidenceComplete === false &&
        stage.qualifiesForHighestStage === false && strings(stage.evidenceIds) &&
        stage.evidenceIds.length === 0 && strings(stage.reasons) &&
        strings(stage.missingChecks) && stage.missingChecks.length > 0 &&
        strings(stage.missingDetails) && stage.missingDetails.length > 0 &&
        strings(stage.missingMetrics) && stage.missingMetrics.length > 0)) return false
  const selfCheck = section.evaluatorSelfCheckFixture
  return isObject(selfCheck) && selfCheck.provenance === 'deterministic_offline_fixture' &&
    selfCheck.notPromotionEvidence === true && selfCheck.allSixStagesPassed === true &&
    selfCheck.highestStage === 'L5' && selfCheck.tenReviewGatesPassed === true &&
    selfCheck.humanApprovalFixturePresent === true && selfCheck.proofHashesVerified === true &&
    selfCheck.datesOrdered === true && selfCheck.nonSkippable === true &&
    section.provenance?.offline === true && section.provenance?.promotionGranted === false
}

function validAuditSlippage(slippage) {
  return isObject(slippage) && slippage.actualNetDeductsReferenceSlippageAgain === false &&
    slippage.doubleDeductionInvariant === true &&
    ['actualNet', 'closingCost', 'cost', 'openingCost', 'referenceGrossPnl',
      'referenceNetAfterSlippageOnce', 'referenceNetBeforeSlippage']
      .every(key => finite(slippage[key])) &&
    near(slippage.referenceNetAfterSlippageOnce, slippage.actualNet, 1e-8)
}

function validAuditMetric(metric) {
  return isObject(metric) && text(metric.symbol) && text(metric.side) &&
    metric.costBasisMethod === 'moving_weighted_average' &&
    nonnegative(metric.closingFees) && nonnegative(metric.openingFees) &&
    finite(metric.settledFunding) && finite(metric.periodGrossPnl) &&
    finite(metric.realizedPnl) && finite(metric.unrealizedPnl) &&
    nonnegative(metric.openQuantity) && finite(metric.marginUsed) &&
    nonnegative(metric.availableBalance) && nonnegative(metric.totalEquity) &&
    finite(metric.actualNet) && finite(metric.contractMultiplier) &&
    positive(metric.contractMultiplier) && validAuditSlippage(metric.slippage) &&
    (metric.openQuantity === 0 || (positive(metric.averageEntryPrice) &&
      positive(metric.markPrice)))
}

function validAuditFixture(fixture) {
  const audit = fixture?.audit
  if (fixture?.provenance !== 'deterministic_offline_fixture' ||
      fixture.notLiveEvidence !== true ||
      fixture.fixtureSchemaVersion !== 'v12.round4.q45-fixture.v1' ||
      fixture.fixtureMode !== 'deterministic_simulator' ||
      fixture.fixtureRawFileSha256 !== null || !hash(fixture.fixtureDigest) ||
      !isObject(audit) || audit.status !== 'PASSED' || audit.mode !== 'deterministic_simulator' ||
      audit.schemaVersion !== 'v12.round4.q45-audit.v1' || audit.dataComplete !== true ||
      audit.complete !== true || audit.riskAllowed !== true ||
      audit.costBasisMethod !== 'moving_weighted_average' ||
      !exact(audit.blockers, []) || !exact(audit.riskBlockers, []) ||
      !text(audit.accountId) || !text(audit.auditId) ||
      audit.accountId !== 'offline-q45-sim') return false
  const account = audit.account
  const attribution = audit.attribution
  const bills = audit.bills
  const invariants = audit.invariants
  const provenance = audit.provenance
  if (!isObject(account) || account.currency !== 'USDT' ||
      account.startingEquity !== 1000 || account.netDeposits !== 50 ||
      account.otherNetCashFlows !== -2 || account.tradingNet !== 40.2 ||
      !near(account.endingEquity, 1088.2) || !near(account.availableBalance, 1048.2) ||
      !near(account.marginUsed, 40) || !text(account.equityFormula) ||
      !near(account.endingEquity - account.startingEquity - account.netDeposits -
        account.otherNetCashFlows, account.tradingNet) ||
      !isObject(bills) || bills.available !== true || bills.balanced !== true ||
      bills.componentComparisonAvailable !== true || !exact(bills.componentMismatches, []) ||
      !exact(bills.flowMismatches, []) || bills.netDeposits !== 50 ||
      bills.otherNetCashFlows !== -2 || !isObject(bills.totals) ||
      Object.values(bills.totals).some(value => !finite(value)) ||
      !isObject(provenance) || provenance.mode !== 'deterministic_simulator' ||
      provenance.fileSha256 !== null || !hash(provenance.fixtureDigest) ||
      !allTrue(provenance.completeness) ||
      !isObject(audit.window) || !iso(audit.window.start) || !iso(audit.window.end) ||
      Date.parse(audit.window.start) >= Date.parse(audit.window.end) ||
      !isObject(audit.unsettledFunding) || !finite(audit.unsettledFunding.amount) ||
      !count(audit.unsettledFunding.count)) return false
  if (!isObject(attribution) ||
      ['accountTradingNet', 'attributionResidual', 'billCashTradingNet',
        'billExplainedTradingNet', 'billVsAttributionDifference', 'endingUnrealizedPnl',
        'externalAttributedNet', 'startingUnrealizedPnl', 'strategyAttributedNet',
        'totalAttributedNet', 'unexplainedDifference'].some(key => !finite(attribution[key])) ||
      attribution.unexplainedDifference !== 0 || attribution.attributionResidual !== 0 ||
      attribution.billVsAttributionDifference !== 0 ||
      attribution.accountTradingNet !== account.tradingNet ||
      attribution.totalAttributedNet !== attribution.accountTradingNet ||
      !near(attribution.strategyAttributedNet + attribution.externalAttributedNet,
        attribution.totalAttributedNet) ||
      !validAuditSlippage(audit.slippage) || audit.slippage.cost !== 3 ||
      audit.slippage.actualNet !== 40.2 ||
      !isObject(invariants) ||
      !sameSet(Object.keys(invariants), [
        'accountAttributionBalanced', 'actualNetDeductsReferenceSlippageAgain',
        'billsBalanced', 'equityBillReconciliationBalanced', 'equityIdentityHolds',
        'slippageDoubleDeductionInvariant',
      ]) ||
      invariants.accountAttributionBalanced !== true ||
      invariants.actualNetDeductsReferenceSlippageAgain !== false ||
      invariants.billsBalanced !== true ||
      invariants.equityBillReconciliationBalanced !== true ||
      invariants.equityIdentityHolds !== true ||
      invariants.slippageDoubleDeductionInvariant !== true) return false
  if (!isObject(audit.metrics) || !sameSet(Object.keys(audit.metrics),
    ['BTC:long', 'BTC:short', 'ETH:long']) ||
    !Object.entries(audit.metrics).every(([key, metric]) =>
      validAuditMetric(metric) && `${metric.symbol}:${metric.side}` === key) ||
    !isObject(audit.products) || Object.keys(audit.products).length !== 2 ||
    !isObject(audit.strategies) || Object.keys(audit.strategies).length !== 3) return false
  return validAuditSlippage(audit.slippage)
}

function validQ45(section) {
  const actual = section?.actualExchangeAccount
  const missing = section?.missingSourceFailClosedFixture
  const boundary = section?.executionLedgerBoundary
  return section?.status === 'offline_fixture_passed_exchange_account_blocked' &&
    isObject(actual) && actual.available === false && actual.verified === false &&
    actual.source === null && actual.account === null && actual.metrics === null &&
    actual.strategies === null && actual.riskAllowed === false &&
    text(actual.reason) && validAuditFixture(section.offlineSimulatorFixture) &&
    isObject(missing) && missing.provenance === 'deterministic_offline_fixture' &&
    missing.notLiveEvidence === true && missing.removedSource === 'positions' &&
    missing.status === 'BLOCKED' && missing.dataComplete === false &&
    missing.riskAllowed === false &&
    containsAll(missing.riskBlockers, ['missing_source:positions']) &&
    missing.unrealizedPnlNull === true &&
    isObject(boundary) && boundary.provenance === 'in_memory_software_boundary_fixture' &&
    boundary.schemaVersion === 'v12.round4.execution-ledger.v2' &&
    boundary.newRiskAllowed === false && boundary.account === null &&
    boundary.availableMargin === null &&
    containsAll(boundary.riskBlockers, ['missing_exchange_snapshot']) &&
    hash(boundary.stateDigest) &&
    section.provenance?.offline === true && section.provenance?.exchangeExportLoaded === false &&
    section.provenance?.liveVerificationClaimed === false
}

function validCompoundingDecision(decision, clean) {
  return isObject(decision) && text(decision.reason) && text(decision.signalId) &&
    text(decision.profile) && text(decision.circuitLevel) &&
    strings(decision.circuitReasons) && boolean(decision.allowNewRisk) &&
    boolean(decision.capsPreserved) && decision.capsPreserved === true &&
    boolean(decision.leverageUnchanged) && decision.leverageUnchanged === true &&
    boolean(decision.tradeTaken) && boolean(decision.reconciliationClean) &&
    decision.reconciliationClean === clean &&
    text(decision.reconciliationStatus) &&
    decision.requestedLeverage === 1 && decision.configuredLeverage === 1 &&
    finite(decision.expectedReconciledSettledEquityUsdt) &&
    nullableNumber(decision.providedReconciledSettledEquityUsdt) &&
    ['effectiveRiskBudgetUsdt', 'riskBudgetBeforeCapUsdt', 'plannedRiskUsdt',
      'notionalUsdt', 'marginUsedUsdt', 'cashAfterTradeUsdt', 'grossPnlUsdt',
      'settledPnlUsdt', 'directCostUsdt', 'fundingCostUsdt', 'drawdownPctFromPeak',
      'riskBasisBeforeUsdt', 'riskBasisAfterUsdt', 'realizedEquityAfterUsdt',
      'pendingReconciledSettledEquityUsdt', 'exposureCapUsdt', 'circuitRiskMultiplier',
      'contracts'].every(key => finite(decision[key]))
}

function validCompoundingPath(path, profile, cleanExpected, expectedReason) {
  if (!isObject(path) || path.profile !== profile || path.initialCapitalUsdt !== 200 ||
      !finite(path.finalRealizedEquityUsdt) || !finite(path.finalRiskBasisUsdt) ||
      !finite(path.finalPendingReconciledSettledEquityUsdt) ||
      !finite(path.totalSettledPnlUsdt) || !nonnegative(path.maximumNotionalUsdt) ||
      !nonnegative(path.maximumRiskBudgetUsdt) || path.maximumRiskBudgetUsdt > 1 + 1e-9 ||
      !nonnegative(path.maxDrawdownUsdt) || !nonnegative(path.maxDrawdownPct) ||
      path.allCapsPreserved !== true || path.leverageUnchanged !== true ||
      path.allReconciliationsClean !== cleanExpected ||
      path.decisionCount !== 176 || !text(path.finalCircuitLevel) ||
      !boolean(path.manualReviewRequired) || !boolean(path.protectedLatched) ||
      !isObject(path.reasonCounts) || !hash(path.decisionsDigest) ||
      Object.values(path.reasonCounts).some(value => !count(value)) ||
      Object.values(path.reasonCounts).reduce((total, value) => total + value, 0) !== path.decisionCount ||
      !validCompoundingDecision(path.firstDecision, cleanExpected) ||
      !validCompoundingDecision(path.lastDecision, cleanExpected) ||
      !near(path.finalPendingReconciledSettledEquityUsdt, path.finalRealizedEquityUsdt) ||
      !near(path.totalSettledPnlUsdt, path.finalRealizedEquityUsdt - path.initialCapitalUsdt) ||
      !near(path.finalRiskBasisUsdt,
        profile === 'fixed_200' ? 200 : path.finalRealizedEquityUsdt)) return false
  return !expectedReason || (path.reasonCounts[expectedReason] === 176 &&
    Object.keys(path.reasonCounts).length === 1)
}

function validCompoundingPolicy(policy) {
  const limits = policy?.limits
  return isObject(policy) && policy.initialCapitalUsdt === 200 &&
    policy.riskFraction === 0.005 && policy.configuredLeverage === 1 &&
    policy.maximumLeverage === 1 && policy.liveMode === false &&
    policy.riskBudgetCapUsdt === null && isObject(limits) &&
    limits.capitalUsdt === 200 && limits.tradeRiskUsdt === 1 &&
    limits.totalRiskUsdt === 4 && limits.productRiskUsdt === 2 &&
    limits.correlatedGroupRiskUsdt === 2 && limits.grossExposureUsdt === 200 &&
    limits.minimumCashBufferUsdt === 60 && limits.netExposureUsdt === null &&
    Array.isArray(limits.correlationGroups) && limits.correlationGroups.length === 1 &&
    exact(limits.correlationGroups[0], ['QQQ', 'SPY'])
}

function validQ46(section) {
  if (section?.scope !== 'offline_reconciled_simulation_fixture_not_exchange_verified' ||
      section.allReconciliationsClean !== true || section.capsPreserved !== true ||
      section.drawdownCircuitApplied !== true || section.leverageUnchanged !== true ||
      section.settledPnlOnlyForNextRisk !== true || section.unrealizedPnlExcluded !== true ||
      section.depositsExcluded !== true || section.reconciledRiskBasisOnly !== true ||
      !text(section.formula) || !hash(section.studyDigest) ||
      !validCompoundingPolicy(section.policy) ||
      !validCompoundingPath(section.fixedPath, 'fixed_200', true) ||
      !validCompoundingPath(section.compoundPath, 'reconciled_effective_equity', true) ||
      !near(section.compoundMinusFixedFinalEquityUsdt,
        section.compoundPath.finalRealizedEquityUsdt - section.fixedPath.finalRealizedEquityUsdt) ||
      section.fixedPath.finalCircuitLevel !== 'open_halted' ||
      section.compoundPath.finalCircuitLevel !== 'open_halted' ||
      section.fixedPath.manualReviewRequired !== true ||
      section.compoundPath.manualReviewRequired !== true) return false
  const inputs = section.inputs
  const placeholders = inputs?.unrealizedAndDepositPlaceholders
  const failed = section.exchangeFailClosedScenario
  const guard = section.liveExpansionGuardFixture
  const ignored = section.ignoredFlowBoundaryFixture
  const example = section.settledRiskBasisExample
  if (!isObject(inputs) || inputs.exchangeReconciliationAvailable !== false ||
      inputs.separateFixedAndCompoundReconciliations !== true ||
      inputs.settledTradeCount !== 176 || inputs.signalCount !== 176 ||
      inputs.reconciliationSource !==
        'deterministic_independent_path_histories_for_offline_fixture' ||
      inputs.source !== 'cached 4H bars, funding, and contract metadata' ||
      !isObject(placeholders) || placeholders.exchangeValuesKnown !== false ||
      placeholders.unrealizedPnlUsdt !== 0 || placeholders.netDepositUsdt !== 0 ||
      !text(placeholders.reason)) return false
  if (!isObject(failed) || failed.provenance !==
      'cached_signals_with_unknown_exchange_reconciliation' ||
      failed.notLiveEvidence !== true || failed.signalCount !== 176 ||
      failed.reconciliationStatus !== 'unknown' ||
      failed.allReconciliationsClean !== false ||
      failed.tradesTaken !== 0 || failed.fixedTradesTaken !== 0 ||
      failed.compoundTradesTaken !== 0 || !hash(failed.studyDigest) ||
      !validCompoundingPath(failed.fixedPath, 'fixed_200', false, 'reconciliation_unknown') ||
      !validCompoundingPath(failed.compoundPath, 'reconciled_effective_equity', false,
        'reconciliation_unknown') ||
      failed.fixedPath.finalRealizedEquityUsdt !== 200 ||
      failed.compoundPath.finalRealizedEquityUsdt !== 200) return false
  if (!isObject(guard) || guard.liveMode !== true ||
      guard.automaticExpansionBlocked !== true ||
      guard.automaticRiskBudgetCapUsdt !== 1 || guard.baselineRiskBudgetUsdt !== 1 ||
      guard.provenance !== 'deterministic_offline_fixture' ||
      !isObject(ignored) || ignored.notLiveEvidence !== true ||
      ignored.ignoredFlowsDidNotChangeRiskBasis !== true ||
      ignored.unrealizedPnlUsdt !== 999 || ignored.netDepositUsdt !== 5000 ||
      !isObject(example) || example.initialCapitalUsdt !== 200 ||
      example.settledPnlTradeCount !== 176 ||
      !near(example.reconciledSettledEquityUsdt, example.riskBasisUsdt) ||
      !near(ignored.riskBasisUsdt, example.riskBasisUsdt)) return false
  return section.provenance?.offline === true &&
    section.provenance?.notLiveEvidence === true &&
    section.provenance?.exchangeReconciliationVerified === false
}

function validSummary(summary, report) {
  const expectedItems = ['Q35', 'Q36', 'Q37', 'Q38', 'Q39', 'Q40', 'Q41', 'Q42', 'Q43', 'Q44', 'Q45', 'Q46']
  const expectedDecision = '离线完成 Q35-Q46 模型与账本核验；交易所账户、余额、持仓、杠杆、成交和现金流均未核验，不新增仓位、不晋级、不连接实盘。'
  const results = summary?.keyResults
  const expected = {
    leverageCheckpointDecisions: Object.keys(report.q35Leverage.cachedCycles).length *
      report.q35Leverage.checkpointCountPerSymbol,
    leverageNewRiskBlocked: report.q35Leverage.allCachedCyclesBlockNewRisk,
    bidirectionalCachedHoldBothAllowed: report.q36Bidirectional.cachedScenario.holdBothAllowed,
    bidirectionalLedgerHedgePositions: report.q36Bidirectional.executionLedger.hedgeMode.positions.length,
    bidirectionalLedgerNetOppositeBlocked:
      report.q36Bidirectional.executionLedger.netMode.oppositeNewRiskBlocked,
    batchCachedFailClosed: !report.q37Batching.cachedMarketPlan.decision.allowed,
    batchFixtureBatchesFilled:
      report.q37Batching.offlineFixtureFlow.close.stateAfter.batchesFilled,
    riskSizingCachedAllRejected: report.q38RiskSizing.cachedFailClosed.allRejected,
    riskBudgetScenarios: report.q39RiskScenarios.scenarios.length,
    riskBudgetSignalCount: report.q39RiskScenarios.sameSignalCount,
    cachedHalfRiskPortfolioValid: report.q40CapitalLimits.cachedHalfRiskPortfolio.evaluation.valid,
    cachedBaseRiskPortfolioValid: report.q40CapitalLimits.cachedBaseRiskAllFour.evaluation.valid,
    circuitCurveFinalLevel:
      report.q41CircuitBreakers.cachedHypotheticalEquityCurve.previousEndLevel,
    circuitCurveTransitions: report.q41CircuitBreakers.cachedHypotheticalEquityCurve.transitions.length,
    dynamicExitFamilies: report.q42DynamicExits.families.length,
    dynamicExitTradeCount: report.q42DynamicExits.inputSummary.tradeCount,
    cachedQueueSelected: report.q43OpportunityQueue.cachedCandidates.selectedCount,
    cachedQueueRejected: report.q43OpportunityQueue.cachedCandidates.rejectedCount,
    promotionHighestStage: report.q44Promotion.highestStage,
    promotionApproved: report.q44Promotion.approved,
    q45FixtureStatus: report.q45Audit.offlineSimulatorFixture.audit.status,
    q45ExchangeAccountAvailable: report.q45Audit.actualExchangeAccount.available,
    q45MissingSourceBlocked: !report.q45Audit.missingSourceFailClosedFixture.riskAllowed,
    compoundMinusFixedFinalEquityUsdt: report.q46Compounding.compoundMinusFixedFinalEquityUsdt,
    compoundingCapsPreserved: report.q46Compounding.capsPreserved,
    compoundingExchangeFailClosedTrades:
      report.q46Compounding.exchangeFailClosedScenario.tradesTaken,
    compoundingOfflineFixtureReconciliationsClean:
      report.q46Compounding.allReconciliationsClean,
    compoundingDrawdownCircuitApplied: report.q46Compounding.drawdownCircuitApplied,
  }
  return isObject(summary) &&
    summary.decision === expectedDecision && summary.mode === 'offline' &&
    summary.permissions?.orders === false && summary.permissions.live === false &&
    summary.permissions.aiOverride === false &&
    summary.accountPositionsVerified === false &&
    summary.exchangeAccountVerified === false && summary.failClosed === true &&
    summary.promotion === false && exact(summary.promoted, []) &&
    exact(summary.items, expectedItems) &&
    summary.offlineFixturesAreLiveEvidence === false &&
    strings(summary.offlineFixturesUsed) && summary.offlineFixturesUsed.length >= 8 &&
    isObject(results) && sameSet(Object.keys(results), Object.keys(expected)) &&
    Object.entries(expected).every(([key, value]) =>
      typeof value === 'number' ? near(results[key], value) : results[key] === value)
}

function valid(report) {
  if (!isObject(report) || report.schemaVersion !== 'V12.4-round4-2' ||
      report.version !== 'V12.4' || report.round !== 4 || report.mode !== 'offline' ||
      report.permissions?.orders !== false || report.permissions.live !== false ||
      report.permissions.aiOverride !== false || report.promotion !== false ||
      report.connectionAttemptedByRunner !== false || !hash(report.id) ||
      report.id !== report.fingerprint || !text(report.manifest) ||
      !report.manifest.includes(report.id) || !strings(report.limitations) ||
      report.limitations.length < 8 || !validData(report.data) ||
      !validQ35(report.q35Leverage) || !validQ36(report.q36Bidirectional) ||
      !validQ37(report.q37Batching) || !validQ38(report.q38RiskSizing) ||
      !validQ39(report.q39RiskScenarios) || !validQ40(report.q40CapitalLimits) ||
      !validQ41(report.q41CircuitBreakers) || !validQ42(report.q42DynamicExits) ||
      !validQ43(report.q43OpportunityQueue) || !validQ44(report.q44Promotion) ||
      !validQ45(report.q45Audit) || !validQ46(report.q46Compounding)) return false
  return validSummary(report.summary, report)
}

const report = computed(() => {
  const value = embedded ? props.offlineReport : latest.value
  return valid(value) ? value : null
})
const selectedLeverageCycle = computed(() =>
  report.value?.q35Leverage.cachedCycles[leverageChoice.value])
const selectedSizingCached = computed(() =>
  report.value?.q38RiskSizing.cachedFailClosed.products[sizingChoice.value])
const selectedSizingFixture = computed(() =>
  report.value?.q38RiskSizing.offlineFixture.products[sizingChoice.value])
const selectedExitVariant = computed(() =>
  report.value?.q42DynamicExits.variants[exitChoice.value])
const mainPeriod = computed(() => report.value?.data.periods['4H'])
const auditFixture = computed(() => report.value?.q45Audit.offlineSimulatorFixture)
const auditResult = computed(() => auditFixture.value?.audit)

const amount = (value, digits = 3) => finite(value) ? value.toFixed(digits) : '—'
const signedAmount = (value, digits = 3) => finite(value) ?
  `${value >= 0 ? '+' : ''}${value.toFixed(digits)}` : '—'
const compact = value => finite(value) ?
  value.toLocaleString('zh-CN', { maximumFractionDigits: 4 }) : '—'
const ratio = (value, digits = 2) => finite(value) ? `${value.toFixed(digits)}%` : '—'
const fraction = (value, digits = 2) => finite(value) ? `${(value * 100).toFixed(digits)}%` : '—'
const tone = value => !finite(value) ? '' : value < 0 ? 'loss' : value > 0 ? 'gain' : ''
const boolName = (value, yes = '是', no = '否') => value ? yes : no
const sideName = value => value === 1 ? '多' : value === -1 ? '空' : '—'
const checkpointName = value => checkpointNames[value] ?? value
const actionName = value => actionNames[value] ?? value
const levelName = value => levelNames[value] ?? value
const familyName = value => familyNames[value] ?? value
const faultName = value => faultNames[value] ?? value
const exitReasonName = value => exitReasonNames[value] ?? value
const reasonName = value => reasonNames[value] ?? value
const stageName = value => value == null ? '无 / null' : value
const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hour12: false,
})
const stamp = value => timestamp(value) ? clock.format(value) : '—'
const isoStamp = value => iso(value) ? clock.format(new Date(value)) : '—'

const controller = new AbortController()
async function refresh() {
  if (embedded || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/round-four', {
      signal: controller.signal, timeout: 12000,
    })
    if (controller.signal.aborted) return
    if (!valid(data)) throw new Error()
    latest.value = data
  } catch (err) {
    if (controller.signal.aborted) return
    latest.value = null
    const status = err.response?.status
    error.value = [401, 403].includes(status) ? '当前账户无权查看第四轮仓位与执行审计。' :
      [404, 503].includes(status) ? '第四轮结果暂不可用，请检查本机报告和登录服务。' :
        '第四轮结果读取失败或校验未通过。'
  } finally {
    loading.value = false
  }
}
onMounted(() => { if (!embedded) refresh() })
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="round-four" aria-label="V12 第四轮仓位与执行审计">
    <header>
      <h2>仓位与执行审计 <small>V12 · 第四轮</small></h2>
      <span class="badge">本地离线 · 交易所未知 · 零正式晋级</span>
      <small v-if="report" class="stamp">
        4H 共同样本　{{ stamp(mainPeriod.start) }} 至 {{ stamp(mainPeriod.end) }} 北京时间
      </small>
      <button v-if="!embedded" type="button" class="outline-action" :disabled="loading" @click="refresh">
        {{ loading ? '读取中…' : '重新读取' }}
      </button>
    </header>

    <p v-if="error || (embedded && !report)" role="alert" class="panel block loss">
      {{ error || '此离线报告未通过校验，无法展示。' }}
    </p>

    <template v-if="report">
      <section class="console" aria-label="第四轮结论总览">
        <div class="console-lead">
          <small>正式策略晋级</small>
          <strong>0 <em>个</em></strong>
          <span>最高阶段 {{ stageName(report.q44Promotion.highestStage) }} · 只读审计</span>
        </div>
        <div class="console-decision">
          <small>离线研究结论</small>
          <h3>{{ report.summary.decision }}</h3>
          <p>模型验证、离线账本与本地模拟器夹具均不能替代交易所账户证据。</p>
        </div>
        <dl class="console-metrics">
          <div><dt>交易所账户</dt><dd class="loss">未核验 / 未知</dd></div>
          <div><dt>新增仓位</dt><dd class="loss">阻断</dd></div>
          <div><dt>Q35 杠杆检查点</dt><dd>{{ report.summary.keyResults.leverageCheckpointDecisions }} <small>项全阻断</small></dd></div>
          <div><dt>Q43 离线队列</dt><dd>{{ report.q43OpportunityQueue.cachedCandidates.selectedCount }} / {{ report.q43OpportunityQueue.cachedCandidates.rejectedCount }} <small>入选 / 拒绝</small></dd></div>
        </dl>
        <p class="console-foot">
          <span>报告 ID {{ report.id }}</span>
          <span>Schema {{ report.schemaVersion }}</span>
          <span>orders = false</span><span>live = false</span><span>aiOverride = false</span>
          <span>promotion = false</span>
        </p>
      </section>

      <section class="boundary-banner" role="note" aria-label="交易所数据与本地夹具边界">
        <div>
          <span class="flag">未知</span>
          <strong>交易所数据未知 · 账户未核验 · 本地夹具不是实盘证据</strong>
        </div>
        <p>交易所实际杠杆、可用保证金、余额、持仓、订单、成交、费用与现金流均为未知；本页结论只验证失败关闭模型和离线账本边界。</p>
        <div class="boundary-grid">
          <span>exchangeAccountVerified = {{ boolName(report.summary.exchangeAccountVerified) }}</span>
          <span>accountPositionsVerified = {{ boolName(report.summary.accountPositionsVerified) }}</span>
          <span>exchangeObservedLeverage = 未知 / null</span>
          <span>availableMargin = 未知 / null</span>
          <span>本地夹具 deterministic_offline_fixture · {{ report.summary.offlineFixturesUsed.length }} 组</span>
          <span>正式晋级 promoted = 0 · roundThreePromotedCandidates = 0</span>
        </div>
      </section>

      <nav class="qnav" aria-label="第四轮 Q35 至 Q46 章节">
        <a href="#q35">Q35 杠杆矩阵</a><a href="#q36">Q36 双向经济</a>
        <a href="#q37">Q37 分批</a><a href="#q38">Q38 风险定量</a>
        <a href="#q39">Q39 风险场景</a><a href="#q40">Q40 资本上限</a>
        <a href="#q41">Q41 熔断</a><a href="#q42">Q42 动态退出</a>
        <a href="#q43">Q43 机会队列</a><a href="#q44">Q44 晋级</a>
        <a href="#q45">Q45 审计对账</a><a href="#q46">Q46 固定 / 复利</a>
      </nav>

      <section id="q35" class="panel block" aria-label="Q35 杠杆矩阵与未知阻断">
        <div class="section-head">
          <div><span class="q">Q35</span><h3>杠杆矩阵 · 未知即阻断新增风险</h3></div>
          <div class="chips">
            <span class="local-only">交易所杠杆未知</span>
            <span>{{ report.q35Leverage.status }}</span>
            <span>减仓 / 平仓始终允许</span>
          </div>
        </div>
        <p class="lead">研究配置的 1× 不代表账户真实杠杆。报告没有执行交易所查询，4 个品种 × 5 个检查点的 20 个组合全部按失败关闭处理。</p>
        <div class="metric-grid">
          <article><small>品种 / 检查点</small><strong>{{ report.q35Leverage.requiredSymbols.length }} × {{ report.q35Leverage.checkpointCountPerSymbol }}</strong><span>启动、入场前、新实例、恢复、配置变更</span></article>
          <article><small>交易所实查杠杆</small><strong class="loss">未知 / null</strong><span>exchangeQueryPerformed = 否</span></article>
          <article><small>新增风险</small><strong class="loss">全部阻断</strong><span>跨品种也不能绕过缺失检查</span></article>
          <article><small>执行账本边界</small><strong class="loss">不新增</strong><span>风险阻断：{{ report.q35Leverage.executionLedgerBoundary.riskBlockers.join(' / ') }}</span></article>
        </div>
        <div class="split">
          <div>
            <div class="scroll" tabindex="0" aria-label="Q35 杠杆矩阵">
              <table>
                <thead><tr><th>品种</th><th>离线配置</th><th>交易所实际</th><th>查询</th><th>新增风险</th><th>减仓 / 平仓</th><th>一致</th></tr></thead>
                <tbody>
                  <tr v-for="(cycle, symbol) in report.q35Leverage.cachedCycles" :key="symbol" :class="{ chosen: leverageChoice === symbol }">
                    <th scope="row"><button type="button" :aria-pressed="leverageChoice === symbol" @click="leverageChoice = symbol">{{ symbol }}</button></th>
                    <td>{{ compact(cycle.expectedOfflineLeverage) }}×</td>
                    <td><span class="bad">未知 / null</span></td>
                    <td><span class="bad">不可用</span></td>
                    <td><span class="bad">阻断</span></td>
                    <td><span class="ok">允许</span></td>
                    <td><span class="bad">否</span></td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p>{{ report.q35Leverage.executionLedgerBoundary.provenance }} · schema {{ report.q35Leverage.executionLedgerBoundary.schemaVersion }} · availableMargin = 未知 / null</p>
          </div>
          <aside aria-live="polite">
            <h4>{{ leverageChoice }} · {{ symbolsZh[leverageChoice] }} 检查点</h4>
            <p>{{ selectedLeverageCycle.decision.symbol }} · {{ selectedLeverageCycle.decision.reasons.join(' / ') }}</p>
            <div class="checkpoint-list">
              <article v-for="step in selectedLeverageCycle.decision.decisions" :key="step.checkpoint">
                <div><b>{{ checkpointName(step.checkpoint) }}</b><code>{{ step.checkpoint }}</code></div>
                <dl>
                  <dt>交易所查询</dt><dd class="loss">不可用</dd>
                  <dt>新增风险</dt><dd class="loss">阻断</dd>
                  <dt>减仓 / 平仓</dt><dd class="ok">允许</dd>
                  <dt>人工复核</dt><dd>{{ boolName(step.manualReviewRequired) }}</dd>
                </dl>
              </article>
            </div>
          </aside>
        </div>
        <div class="subhead">
          <div><span class="q">Q35</span><h4>确定性离线控制夹具</h4></div>
          <span class="note">仅验证规则契约，不是交易所观测</span>
        </div>
        <div class="card-grid five">
          <article v-for="(item, name) in report.q35Leverage.offlineFixtureChecks.cases" :key="name">
            <small>{{ name }}</small>
            <strong :class="item.allowNewRisk ? 'gain' : 'loss'">{{ item.allowNewRisk ? '新增允许（仅夹具）' : '新增阻断' }}</strong>
            <span>观察 {{ item.observedLeverage == null ? '未知 / null' : compact(item.observedLeverage) + '×' }} · 配置 {{ compact(item.expectedLeverage) }}×</span>
            <p>{{ item.reasons.map(reasonName).join(' / ') || '观测一致' }}</p>
          </article>
        </div>
      </section>

      <section id="q36" class="panel block" aria-label="Q36 双向持仓经济性">
        <div class="section-head">
          <div><span class="q">Q36</span><h3>双向持仓经济学 · 缓存拒绝，夹具分模式</h3></div>
          <div class="chips"><span class="local-only">双向夹具离线</span><span>Hedge / Net 账本边界</span><span>账户数据未核验</span></div>
        </div>
        <div class="two-col">
          <article class="decision-box">
            <div class="card-head"><span class="tag bad">缓存结论</span><span>{{ report.q36Bidirectional.cachedScenario.provenance }}</span></div>
            <h4>BTC 旧多仓 + 新空候选</h4>
            <strong class="loss">holdBothAllowed = false · {{ actionName(report.q36Bidirectional.cachedScenario.decision.selectedAction) }}</strong>
            <div class="figure-grid">
              <div><small>维持旧仓</small><b>{{ signedAmount(report.q36Bidirectional.cachedScenario.decision.existingNetIfHeldUsdt) }}</b></div>
              <div><small>关闭旧仓</small><b>{{ signedAmount(report.q36Bidirectional.cachedScenario.decision.closeExistingNetUsdt) }}</b></div>
              <div><small>双向持有</small><b>{{ signedAmount(report.q36Bidirectional.cachedScenario.decision.holdBothNetUsdt) }}</b></div>
              <div><small>缩减旧仓</small><b>{{ signedAmount(report.q36Bidirectional.cachedScenario.decision.reduceExistingNetUsdt) }}</b></div>
              <div><small>新候选净额</small><b>{{ signedAmount(report.q36Bidirectional.cachedScenario.decision.candidateNetUsdt) }}</b></div>
              <div><small>额外持有成本</small><b>{{ amount(report.q36Bidirectional.cachedScenario.decision.incrementalHoldBothCostUsdt) }}</b></div>
            </div>
            <div class="reason-tags"><span v-for="reason in report.q36Bidirectional.cachedScenario.decision.reasons" :key="reason">{{ reasonName(reason) }} <code>{{ reason }}</code></span></div>
          </article>
          <article class="decision-box fixture-box">
            <div class="card-head"><span class="tag warning">确定性离线夹具</span><span>{{ report.q36Bidirectional.offlineFixture.provenance }}</span></div>
            <h4>仅夹具证明模型能区分独立论点与重复信号</h4>
            <strong class="gain">夹具 holdBothAllowed = true · {{ actionName(report.q36Bidirectional.offlineFixture.decision.selectedAction) }}</strong>
            <dl class="ledger">
              <dt>独立论点夹具净额</dt><dd>{{ signedAmount(report.q36Bidirectional.offlineFixture.decision.holdBothNetUsdt) }}</dd>
              <dt>相对关闭旧仓</dt><dd>{{ signedAmount(report.q36Bidirectional.offlineFixture.decision.holdBothVsCloseUsdt) }}</dd>
              <dt>相对缩减旧仓</dt><dd>{{ signedAmount(report.q36Bidirectional.offlineFixture.decision.holdBothVsReduceUsdt) }}</dd>
              <dt>重复信号决定</dt><dd class="loss">{{ actionName(report.q36Bidirectional.offlineFixture.duplicateSignalDecision.selectedAction) }}</dd>
              <dt>重复信号原因</dt><dd>{{ report.q36Bidirectional.offlineFixture.duplicateSignalDecision.reasons.map(reasonName).join(' / ') }}</dd>
            </dl>
            <p>缓存请求的旧仓与新候选证据均未核验；夹具的成功不能解释为当前账户可以同时持有双向仓位。</p>
          </article>
        </div>
        <div class="subhead">
          <div><span class="q">Q36</span><h4>执行账本 · Hedge 与 Net 模式</h4></div>
          <span class="note">offlineOnly = 是 · accountDataVerified = 否</span>
        </div>
        <div class="two-col">
          <article class="ledger-card">
            <div class="card-head"><b>Hedge 模式</b><span class="tag ok">两腿并存</span></div>
            <p>持仓 {{ report.q36Bidirectional.executionLedger.hedgeMode.positions.length }} 条；post-long / post-both 对账均通过离线夹具。</p>
            <div class="scroll" tabindex="0" aria-label="Hedge 模式离线持仓">
              <table>
                <thead><tr><th>品种 / 方向</th><th>策略</th><th>数量</th><th>均价</th><th>标记价</th><th>来源</th></tr></thead>
                <tbody>
                  <tr v-for="position in report.q36Bidirectional.executionLedger.hedgeMode.positions" :key="position.positionKey">
                    <th scope="row">{{ position.symbol }} · {{ position.side === 'long' ? '多' : '空' }}</th>
                    <td>{{ position.strategyId }}</td><td>{{ compact(position.quantity) }}</td>
                    <td>{{ compact(position.avgEntryPrice) }}</td><td>{{ compact(position.markPrice) }}</td>
                    <td>{{ position.source }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </article>
          <article class="ledger-card">
            <div class="card-head"><b>Net 模式</b><span class="tag bad">反向新风险阻断</span></div>
            <p>{{ report.q36Bidirectional.executionLedger.netMode.oppositeBlockedMessage }}</p>
            <dl class="ledger">
              <dt>oppositeNewRiskBlocked</dt><dd class="ok">{{ boolName(report.q36Bidirectional.executionLedger.netMode.oppositeNewRiskBlocked) }}</dd>
              <dt>当前离线持仓</dt><dd>{{ report.q36Bidirectional.executionLedger.netMode.positions.length }} 条 · BTC long</dd>
              <dt>Post-long 对账</dt><dd>{{ boolName(report.q36Bidirectional.executionLedger.netMode.postLongReconciliation.reconciled) }}</dd>
              <dt>状态摘要</dt><dd><code>{{ report.q36Bidirectional.executionLedger.netMode.stateDigest }}</code></dd>
            </dl>
          </article>
        </div>
      </section>

      <section id="q37" class="panel block" aria-label="Q37 分批建仓与退出">
        <div class="section-head">
          <div><span class="q">Q37</span><h3>三批计划 · 禁止摊平与第四批</h3></div>
          <div class="chips"><span class="local-only">无交易所成交</span><span>缓存计划失败关闭</span><span>夹具三批完成</span></div>
        </div>
        <div class="metric-grid">
          <article><small>缓存计划</small><strong class="loss">拒绝</strong><span>{{ report.q37Batching.cachedMarketPlan.decision.reasons.map(reasonName).join(' / ') }}</span></article>
          <article><small>计划批次数</small><strong>{{ report.q37Batching.cachedMarketPlan.plan.maxBatches }} 批</strong><span>批次风险总额 {{ amount(report.q37Batching.cachedMarketPlan.plan.totalRiskBudgetUsdt, 2) }} USDT</span></article>
          <article><small>夹具实际批次</small><strong>{{ report.q37Batching.offlineFixtureFlow.close.stateAfter.batchesFilled }} 批</strong><span>首笔、加仓、加仓均仅存在于离线夹具</span></article>
          <article><small>部分止盈 / 全平</small><strong>{{ actionName(report.q37Batching.offlineFixtureFlow.partialTakeProfit.action) }}</strong><span>剩余数量 {{ compact(report.q37Batching.offlineFixtureFlow.partialTakeProfit.remainingQuantity) }} → 全平 0</span></article>
        </div>
        <div class="split">
          <div>
            <div class="subhead"><div><span class="q">Q37</span><h4>缓存计划：证据未核验即拒绝</h4></div></div>
            <div class="batch-strip">
              <article v-for="batch in report.q37Batching.cachedMarketPlan.plan.batches" :key="batch.batchNumber">
                <small>Batch {{ batch.batchNumber }}</small><b>{{ amount(batch.maxRiskUsdt, 2) }} USDT 风险</b>
                <span>名义上限 {{ amount(batch.maxNotionalUsdt, 0) }} USDT</span>
              </article>
            </div>
            <p>{{ report.q37Batching.cachedMarketPlan.request.evidenceId }} · evidenceVerified = {{ boolName(report.q37Batching.cachedMarketPlan.request.evidenceVerified) }} · 目标批次 {{ report.q37Batching.cachedMarketPlan.request.batchNumber }}</p>
            <div class="scroll" tabindex="0" aria-label="分批夹具记录">
              <table>
                <thead><tr><th>动作</th><th>批次</th><th>数量</th><th>增量风险</th><th>计划余量</th><th>批次上限</th><th>总计划风险</th><th>结论</th></tr></thead>
                <tbody>
                  <tr v-for="item in report.q37Batching.offlineFixtureFlow.entries" :key="item.request.batchNumber">
                    <th scope="row">{{ actionName(item.decision.action) }}</th>
                    <td>{{ item.request.batchNumber }}</td><td>{{ compact(item.request.quantity) }}</td>
                    <td>{{ signedAmount(item.decision.incrementalRiskUsdt) }}</td>
                    <td>{{ amount(item.decision.planRiskRemainingUsdt) }}</td>
                    <td>{{ amount(item.decision.plannedBatchRiskLimitUsdt) }}</td>
                    <td>{{ amount(item.decision.recalculatedTotalRiskUsdt) }}</td>
                    <td><span class="ok">{{ item.decision.allowed ? '允许（夹具）' : '拒绝' }}</span></td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
          <aside>
            <h4>退出与保护规则</h4>
            <dl class="ledger">
              <dt>部分止盈比例</dt><dd>{{ fraction(report.q37Batching.offlineFixtureFlow.partialTakeProfit.closedFraction) }}</dd>
              <dt>部分止盈净实现</dt><dd>{{ signedAmount(report.q37Batching.offlineFixtureFlow.partialTakeProfit.netRealizedPnlUsdt) }} USDT</dd>
              <dt>减仓后剩余</dt><dd>{{ compact(report.q37Batching.offlineFixtureFlow.derisk.remainingQuantity) }}</dd>
              <dt>全平后计划风险</dt><dd>{{ amount(report.q37Batching.offlineFixtureFlow.close.stateAfter.plannedRiskUsdt) }}</dd>
              <dt>全平累计已实现</dt><dd>{{ signedAmount(report.q37Batching.offlineFixtureFlow.close.cumulativeRealizedPnlUsdt) }} USDT</dd>
            </dl>
            <h5>拒绝保护</h5>
            <div class="reason-tags">
              <span>第四批：{{ report.q37Batching.offlineFixtureFlow.guardCases.fourthBatch.reasons.map(reasonName).join(' / ') }}</span>
              <span>向下摊平：{{ report.q37Batching.offlineFixtureFlow.guardCases.averagingDown.reasons.map(reasonName).join(' / ') }}</span>
            </div>
          </aside>
        </div>
      </section>

      <section id="q38" class="panel block" aria-label="Q38 风险定量仓位">
        <div class="section-head">
          <div><span class="q">Q38</span><h3>风险定量 · 未知保证金与深度占位</h3></div>
          <div class="chips"><span class="local-only">真实保证金 / 深度未知</span><span>缓存 4 品全拒</span><span>夹具仅验证公式</span></div>
        </div>
        <p class="formula-line">{{ report.q38RiskSizing.formula }}</p>
        <div class="split sizing">
          <div>
            <div class="scroll" tabindex="0" aria-label="Q38 四产品缓存仓位与夹具">
              <table>
                <thead><tr><th>产品</th><th>允许风险</th><th>缓存公式名义</th><th>缓存结论</th><th>缓存原因</th><th>夹具名义</th><th>夹具计划风险</th><th>夹具缺口压力损失</th></tr></thead>
                <tbody>
                  <tr v-for="(product, symbol) in report.q38RiskSizing.cachedFailClosed.products" :key="symbol" :class="{ chosen: sizingChoice === symbol }">
                    <th scope="row"><button type="button" :aria-pressed="sizingChoice === symbol" @click="sizingChoice = symbol">{{ symbol }}</button></th>
                    <td>{{ amount(product.input.allowed_loss_usdt, 2) }}</td>
                    <td>{{ amount(product.decision.formulaRequestedNotionalUsdt) }}</td>
                    <td><span class="bad">拒绝</span></td>
                    <td class="reason-cell">{{ product.decision.reasons.map(reasonName).join(' / ') }}</td>
                    <td>{{ amount(report.q38RiskSizing.offlineFixture.products[symbol].decision.approvedNotionalUsdt) }}</td>
                    <td>{{ amount(report.q38RiskSizing.offlineFixture.products[symbol].decision.plannedStopRiskUsdt) }}</td>
                    <td>{{ amount(report.q38RiskSizing.offlineFixture.products[symbol].decision.gapStressLossUsdt) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p>夹具假设可用保证金 {{ amount(report.q38RiskSizing.offlineFixture.assumptions.availableMarginUsdt, 0) }} USDT、一档深度 {{ amount(report.q38RiskSizing.offlineFixture.assumptions.topLevelDepthNotionalUsdt, 0) }} USDT；这些值不是账户或盘口事实。</p>
          </div>
          <aside aria-live="polite">
            <h4>{{ sizingChoice }} · {{ symbolsZh[sizingChoice] }} 定量明细</h4>
            <dl class="ledger">
              <dt>输入快照价格</dt><dd>{{ amount(selectedSizingCached.input.price) }}</dd>
              <dt>交易所实际杠杆</dt><dd class="loss">未知 / null</dd>
              <dt>可用保证金</dt><dd class="loss">未知 / null</dd>
              <dt>一档深度名义</dt><dd class="loss">未知 / null</dd>
              <dt>保守占位保证金</dt><dd>{{ amount(selectedSizingCached.failClosedPlaceholders.availableMarginUsdt, 2) }} USDT</dd>
              <dt>保守占位深度</dt><dd>{{ amount(selectedSizingCached.failClosedPlaceholders.topLevelDepthNotionalUsdt) }} USDT</dd>
              <dt>止损率 / 往返成本率</dt><dd>{{ fraction(selectedSizingCached.input.stop_rate) }} / {{ fraction(selectedSizingCached.input.round_trip_cost_rate) }}</dd>
              <dt>夹具批准合约</dt><dd class="ok">{{ compact(selectedSizingFixture.decision.approvedContracts) }} 张（仅夹具）</dd>
              <dt>夹具约束</dt><dd>{{ selectedSizingFixture.decision.bindingConstraints.join(' / ') }}</dd>
              <dt>夹具现金缓冲剩余</dt><dd>{{ amount(selectedSizingFixture.decision.cashBufferRemainingUsdt) }} USDT</dd>
            </dl>
            <h5>保守约束上限</h5>
            <div class="pair-list">
              <div v-for="cap in selectedSizingCached.decision.constraintCapsUsdt" :key="cap[0]">
                <span>{{ cap[0] }}</span><b>{{ amount(cap[1]) }} USDT</b>
              </div>
            </div>
          </aside>
        </div>
      </section>

      <section id="q39" class="panel block" aria-label="Q39 四档风险预算场景">
        <div class="section-head">
          <div><span class="q">Q39</span><h3>四档风险预算 · 同一批 {{ report.q39RiskScenarios.sameSignalCount }} 个信号</h3></div>
          <div class="chips"><span>{{ report.q39RiskScenarios.source }}</span><span>非独立样本外</span><span>全部离线回测</span></div>
        </div>
        <p class="formula-line">{{ report.q39RiskScenarios.formula }}</p>
        <div class="scroll" tabindex="0" aria-label="Q39 风险预算场景表">
          <table>
            <thead><tr><th>风险比例</th><th>风险预算</th><th>成交 / 跳过</th><th>价格毛利</th><th>直接成本</th><th>资金费</th><th>净损益</th><th>最大回撤</th><th>期末权益</th><th>相对基准净额</th><th>相对基准回撤</th></tr></thead>
            <tbody>
              <tr v-for="scenario in report.q39RiskScenarios.scenarios" :key="scenario.riskFraction" :class="{ chosen: scenario.riskFraction === report.q39RiskScenarios.baselineRiskFraction }">
                <th scope="row">{{ fraction(scenario.riskFraction) }} <small v-if="scenario.riskFraction === report.q39RiskScenarios.baselineRiskFraction">基准</small></th>
                <td>{{ amount(scenario.riskBudgetUsdt, 2) }}</td>
                <td>{{ scenario.tradesTaken }} / {{ scenario.tradesSkipped }}</td>
                <td>{{ signedAmount(scenario.grossPnlUsdt, 2) }}</td>
                <td>{{ amount(scenario.directCostUsdt, 2) }}</td>
                <td>{{ signedAmount(scenario.fundingCostUsdt, 2) }}</td>
                <td><span :class="tone(scenario.totalNetPnlUsdt)">{{ signedAmount(scenario.totalNetPnlUsdt, 3) }}</span></td>
                <td class="loss">{{ amount(scenario.maxDrawdownUsdt, 2) }} <small>({{ ratio(scenario.maxDrawdownPct) }})</small></td>
                <td>{{ amount(scenario.finalEquityUsdt, 2) }}</td>
                <td v-for="pair in report.q39RiskScenarios.netDeltaVsBaselineUsdt.filter(row => row[0] === scenario.riskFraction)" :key="pair[0]" :class="tone(pair[1])">{{ signedAmount(pair[1], 3) }}</td>
                <td v-for="pair in report.q39RiskScenarios.drawdownDeltaVsBaselineUsdt.filter(row => row[0] === scenario.riskFraction)" :key="pair[0]" :class="tone(pair[1])">{{ signedAmount(pair[1], 3) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="signal-strip">
          <span>样本 {{ report.q39RiskScenarios.signalSummary.firstEntryUtc }} 至 {{ report.q39RiskScenarios.signalSummary.lastEntryUtc }}</span>
          <span>多 / 空 {{ report.q39RiskScenarios.signalSummary.bySide.long }} / {{ report.q39RiskScenarios.signalSummary.bySide.short }}</span>
          <span v-for="(value, symbol) in report.q39RiskScenarios.signalSummary.bySymbol" :key="symbol">{{ symbol }} {{ value }}</span>
          <span>comparisonDigest {{ report.q39RiskScenarios.comparisonDigest }}</span>
        </div>
      </section>

      <section id="q40" class="panel block" aria-label="Q40 资本与组合上限">
        <div class="section-head">
          <div><span class="q">Q40</span><h3>资本上限 · 现金缓冲与边界违例</h3></div>
          <div class="chips"><span class="local-only">实际账户组合未知</span><span>离线组合夹具</span><span>基准 200 USDT</span></div>
        </div>
        <div class="policy-grid">
          <div><small>交易本金</small><b>{{ report.q40CapitalLimits.policy.capitalUsdt }} USDT</b></div>
          <div><small>单笔风险</small><b>{{ report.q40CapitalLimits.policy.tradeRiskUsdt }} USDT</b></div>
          <div><small>总风险</small><b>{{ report.q40CapitalLimits.policy.totalRiskUsdt }} USDT</b></div>
          <div><small>单品风险</small><b>{{ report.q40CapitalLimits.policy.productRiskUsdt }} USDT</b></div>
          <div><small>相关组风险</small><b>{{ report.q40CapitalLimits.policy.correlatedGroupRiskUsdt }} USDT</b><span>QQQ + SPY</span></div>
          <div><small>总名义上限 (1×)</small><b>{{ report.q40CapitalLimits.policy.grossExposureUsdt }} USDT</b></div>
          <div><small>最低现金缓冲</small><b>{{ report.q40CapitalLimits.policy.minimumCashBufferUsdt }} USDT</b></div>
          <div><small>可选净敞口上限</small><b>null / 未设</b></div>
        </div>
        <div class="subhead"><div><span class="q">Q40</span><h4>缓存组合对照</h4></div><span class="note">Round 3 更严格总名义 140 USDT 仍可保持现金缓冲</span></div>
        <div class="three-col">
          <article class="portfolio-card bad-card">
            <div class="card-head"><b>全仓 1 USDT 风险</b><span class="tag bad">无效</span></div>
            <strong>{{ amount(report.q40CapitalLimits.cachedBaseRiskAllFour.evaluation.metrics.grossExposureUsdt, 2) }} / 200</strong>
            <span>总名义 · 现金缓冲 {{ amount(report.q40CapitalLimits.cachedBaseRiskAllFour.evaluation.metrics.availableCashBufferUsdt, 2) }}</span>
            <p>违规：{{ report.q40CapitalLimits.cachedBaseRiskAllFour.evaluation.violations.map(item => reasonName(item.code)).join(' / ') }}</p>
          </article>
          <article class="portfolio-card ok-card">
            <div class="card-head"><b>半风险组合</b><span class="tag ok">有效</span></div>
            <strong>{{ amount(report.q40CapitalLimits.cachedHalfRiskPortfolio.evaluation.metrics.grossExposureUsdt, 2) }} / 200</strong>
            <span>总名义 · 现金缓冲 {{ amount(report.q40CapitalLimits.cachedHalfRiskPortfolio.evaluation.metrics.availableCashBufferUsdt, 2) }}</span>
            <p>总风险 {{ amount(report.q40CapitalLimits.cachedHalfRiskPortfolio.evaluation.metrics.totalPlannedRiskUsdt, 3) }} USDT · 无违例</p>
          </article>
          <article class="portfolio-card ok-card">
            <div class="card-head"><b>140 USDT 严格总名义</b><span class="tag ok">有效</span></div>
            <strong>{{ amount(report.q40CapitalLimits.cachedStricter140Portfolio.evaluation.metrics.grossExposureUsdt, 2) }} / 140</strong>
            <span>总名义 · 现金缓冲 {{ amount(report.q40CapitalLimits.cachedStricter140Portfolio.evaluation.metrics.availableCashBufferUsdt, 2) }}</span>
            <p>准入探针 {{ report.q40CapitalLimits.cachedAdmissionProbe.candidate.symbol }} 新增 80 USDT 被拒绝：{{ report.q40CapitalLimits.cachedAdmissionProbe.decision.reasons.map(reasonName).join(' / ') }}</p>
          </article>
        </div>
        <div class="scroll boundary-table" tabindex="0" aria-label="Q40 边界夹具">
          <table>
            <thead><tr><th>边界夹具</th><th>有效</th><th>总名义</th><th>计划风险</th><th>现金缓冲</th><th>违例</th></tr></thead>
            <tbody>
              <tr v-for="(item, name) in report.q40CapitalLimits.offlineBoundaryFixtures.cases" :key="name">
                <th scope="row"><code>{{ name }}</code></th>
                <td><span :class="item.valid ? 'ok' : 'bad'">{{ item.valid ? '通过' : '阻断' }}</span></td>
                <td>{{ amount(item.metrics.grossExposureUsdt, 2) }}</td>
                <td>{{ amount(item.metrics.totalPlannedRiskUsdt, 3) }}</td>
                <td>{{ amount(item.metrics.availableCashBufferUsdt, 2) }}</td>
                <td class="reason-cell">{{ item.violations.map(violation => reasonName(violation.code) + ' ' + violation.observed + ' / ' + violation.limit).join('；') || '无' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section id="q41" class="panel block" aria-label="Q41 熔断与操作故障">
        <div class="section-head">
          <div><span class="q">Q41</span><h3>熔断阈值 · 操作故障保护与人工复位</h3></div>
          <div class="chips"><span class="local-only">非账户实时权益</span><span>8 类操作故障</span><span>保护后人工复位</span></div>
        </div>
        <div class="threshold-grid">
          <article><small>日内亏损暂停</small><strong>{{ ratio(report.q41CircuitBreakers.thresholds.dailyLossPausePct, 1) }}</strong><span>daily_paused</span></article>
          <article><small>周度亏损暂停</small><strong>{{ ratio(report.q41CircuitBreakers.thresholds.weeklyLossPausePct, 1) }}</strong><span>weekly_paused</span></article>
          <article><small>回撤降风险</small><strong>{{ ratio(report.q41CircuitBreakers.thresholds.drawdownRiskReductionPct, 1) }}</strong><span>风险倍率 {{ report.q41CircuitBreakers.thresholds.riskReductionMultiplier }}×</span></article>
          <article><small>回撤停止新开</small><strong>{{ ratio(report.q41CircuitBreakers.thresholds.drawdownOpenHaltPct, 1) }}</strong><span>open_halted</span></article>
          <article><small>回撤保护锁定</small><strong>{{ ratio(report.q41CircuitBreakers.thresholds.drawdownProtectPct, 1) }}</strong><span>protected · 人工复位</span></article>
          <article><small>操作故障</small><strong>{{ report.q41CircuitBreakers.thresholds.operationalFaults.length }} 类</strong><span>其中 {{ report.q41CircuitBreakers.thresholds.severeOperationalFaults.length }} 类严重故障需锁定</span></article>
        </div>
        <div class="two-col">
          <article class="ledger-card">
            <div class="card-head"><b>缓存假设权益曲线</b><span class="tag warning">未对历史成交实际熔断</span></div>
            <dl class="ledger">
              <dt>评估点 / 最大回撤</dt><dd>{{ report.q41CircuitBreakers.cachedHypotheticalEquityCurve.evaluatedPoints }} / {{ ratio(report.q41CircuitBreakers.cachedHypotheticalEquityCurve.maxDrawdownPct) }}</dd>
              <dt>期末假设权益</dt><dd>{{ amount(report.q41CircuitBreakers.cachedHypotheticalEquityCurve.finalEquityUsdt, 2) }} USDT</dd>
              <dt>末状态</dt><dd class="loss">{{ levelName(report.q41CircuitBreakers.cachedHypotheticalEquityCurve.previousEndLevel) }} / {{ report.q41CircuitBreakers.cachedHypotheticalEquityCurve.previousEndLevel }}</dd>
              <dt>notLiveAccountEquity</dt><dd>{{ boolName(report.q41CircuitBreakers.cachedHypotheticalEquityCurve.notLiveAccountEquity) }}</dd>
            </dl>
            <div class="level-counts">
              <span v-for="level in circuitLevels" :key="level">{{ levelName(level) }} <b>{{ report.q41CircuitBreakers.cachedHypotheticalEquityCurve.levelCounts[level] }}</b></span>
            </div>
          </article>
          <article class="ledger-card">
            <div class="card-head"><b>状态迁移</b><span>{{ report.q41CircuitBreakers.cachedHypotheticalEquityCurve.transitions.length }} 次</span></div>
            <div class="transition-list">
              <div v-for="(item, index) in report.q41CircuitBreakers.cachedHypotheticalEquityCurve.transitions" :key="index">
                <span>{{ isoStamp(item.at) }}</span><b>{{ levelName(item.level) }}</b>
                <small>{{ item.reasons.map(reasonName).join(' / ') || '正常' }}</small>
              </div>
            </div>
          </article>
        </div>
        <div class="two-col">
          <div>
            <div class="subhead"><div><span class="q">Q41</span><h4>阈值夹具</h4></div></div>
            <div class="scroll" tabindex="0" aria-label="Q41 阈值夹具">
              <table>
                <thead><tr><th>场景</th><th>级别</th><th>允许新开</th><th>风险倍率</th><th>减仓 / 平仓</th><th>人工复核</th></tr></thead>
                <tbody>
                  <tr v-for="(decision, name) in report.q41CircuitBreakers.offlineThresholdFixtures.cases" :key="name">
                    <th scope="row"><code>{{ name }}</code></th>
                    <td>{{ levelName(decision.level) }}</td>
                    <td><span :class="decision.allowNewRisk ? 'ok' : 'bad'">{{ boolName(decision.allowNewRisk) }}</span></td>
                    <td>{{ decision.riskMultiplier }}×</td>
                    <td>是 / 是</td><td>{{ boolName(decision.manualReviewRequired) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
          <div>
            <div class="subhead"><div><span class="q">Q41</span><h4>操作故障与保护锁</h4></div></div>
            <div class="fault-grid">
              <span v-for="name in report.q41CircuitBreakers.thresholds.operationalFaults" :key="name">
                {{ faultName(name) }} <b>{{ report.q41CircuitBreakers.offlineOperationalFaultFixtures.cases[name].manualResetRequired ? '锁定' : '保护' }}</b>
              </span>
            </div>
            <dl class="ledger compact-ledger">
              <dt>未人工复位</dt><dd class="loss">latched = 是 · 继续拒绝新开</dd>
              <dt>夹具手动复位后</dt><dd class="ok">latched = 否 · 回到 {{ levelName(report.q41CircuitBreakers.offlineLatchFixtures.manuallyResetOfflineFixture.level) }}</dd>
              <dt>真实账户执行复位</dt><dd>{{ boolName(report.q41CircuitBreakers.provenance.manualResetPerformedOnRealAccount) }}</dd>
            </dl>
          </div>
        </div>
      </section>

      <section id="q42" class="panel block" aria-label="Q42 八类动态退出">
        <div class="section-head">
          <div><span class="q">Q42</span><h3>动态退出 · 八个家族同入口、同成本、同资金费</h3></div>
          <div class="chips"><span>{{ report.q42DynamicExits.inputSummary.tradeCount }} 笔 4H 交易</span><span>多 {{ report.q42DynamicExits.inputSummary.bySide.long }} / 空 {{ report.q42DynamicExits.inputSummary.bySide.short }}</span><span>止损从未扩大</span></div>
        </div>
        <div class="segmented" role="group" aria-label="选择退出规则家族">
          <button v-for="family in report.q42DynamicExits.families" :key="family" type="button" :aria-pressed="exitChoice === family" @click="exitChoice = family">{{ familyName(family) }}</button>
        </div>
        <div class="split exit-layout">
          <div>
            <div class="scroll" tabindex="0" aria-label="Q42 退出家族比较">
              <table>
                <thead><tr><th>退出规则</th><th>净损益</th><th>相对固定止损</th><th>收益率</th><th>入场成本</th><th>退出成本</th><th>资金费</th><th>多笔成交</th><th>止损扩大次数</th></tr></thead>
                <tbody>
                  <tr v-for="family in report.q42DynamicExits.families" :key="family" :class="{ chosen: exitChoice === family }">
                    <th scope="row">{{ familyName(family) }} <code>{{ family }}</code></th>
                    <td><span :class="tone(report.q42DynamicExits.variants[family].netPnlUsdt)">{{ signedAmount(report.q42DynamicExits.variants[family].netPnlUsdt) }}</span></td>
                    <td :class="tone(report.q42DynamicExits.variants[family].deltaVsFixedStopUsdt)">{{ signedAmount(report.q42DynamicExits.variants[family].deltaVsFixedStopUsdt) }} <small>({{ ratio(report.q42DynamicExits.variants[family].deltaVsFixedStopPct) }})</small></td>
                    <td :class="tone(report.q42DynamicExits.variants[family].netReturnPct)">{{ ratio(report.q42DynamicExits.variants[family].netReturnPct) }}</td>
                    <td>{{ amount(report.q42DynamicExits.variants[family].entryCostUsdt, 2) }}</td>
                    <td>{{ amount(report.q42DynamicExits.variants[family].exitCostUsdt, 2) }}</td>
                    <td>{{ signedAmount(report.q42DynamicExits.variants[family].fundingCostUsdt, 3) }}</td>
                    <td>{{ report.q42DynamicExits.variants[family].tradeCountWithMultipleFills }}</td>
                    <td>{{ report.q42DynamicExits.variants[family].stopWideningBlockedCount }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p>{{ report.q42DynamicExits.inputSummary.entryRule }} · {{ report.q42DynamicExits.inputSummary.fundingSource }} · 单边成本 {{ fraction(report.q42DynamicExits.inputSummary.costPolicyPerSide) }}</p>
          </div>
          <aside aria-live="polite">
            <h4>{{ familyName(exitChoice) }} · {{ exitChoice }}</h4>
            <strong :class="tone(selectedExitVariant.netPnlUsdt)">{{ signedAmount(selectedExitVariant.netPnlUsdt) }} USDT</strong>
            <dl class="ledger">
              <dt>相对固定止损</dt><dd :class="tone(selectedExitVariant.deltaVsFixedStopUsdt)">{{ signedAmount(selectedExitVariant.deltaVsFixedStopUsdt) }} USDT</dd>
              <dt>毛利</dt><dd>{{ signedAmount(selectedExitVariant.grossPnlUsdt) }} USDT</dd>
              <dt>入场 + 退出成本</dt><dd>{{ amount(selectedExitVariant.entryCostUsdt) }} + {{ amount(selectedExitVariant.exitCostUsdt) }}</dd>
              <dt>资金费</dt><dd>{{ signedAmount(selectedExitVariant.fundingCostUsdt, 4) }}</dd>
              <dt>止损扩大</dt><dd class="ok">{{ boolName(selectedExitVariant.stopWidened) ? '是' : '否' }}</dd>
            </dl>
            <h5>退出原因分布</h5>
            <div class="reason-tags">
              <span v-for="(value, reason) in selectedExitVariant.exitReasons" :key="reason">{{ exitReasonName(reason) }} <b>{{ value }}</b></span>
            </div>
          </aside>
        </div>
        <details class="trade-details">
          <summary>查看 {{ familyName(exitChoice) }} 的 {{ selectedExitVariant.trades.length }} 笔逐笔回放</summary>
          <div class="scroll" tabindex="0" aria-label="Q42 选中家族逐笔交易">
            <table>
              <thead><tr><th>交易</th><th>持有 K 线</th><th>退出原因</th><th>成交笔数</th><th>退出价</th><th>毛利</th><th>净利</th><th>收益率</th><th>止损</th></tr></thead>
              <tbody>
                <tr v-for="trade in selectedExitVariant.trades" :key="trade.tradeId">
                  <th scope="row"><code>{{ trade.tradeId }}</code></th>
                  <td>{{ trade.barsHeld }}</td><td>{{ exitReasonName(trade.exitReason) }}</td>
                  <td>{{ trade.fillCount }}</td><td>{{ compact(trade.exitPrice) }}</td>
                  <td>{{ signedAmount(trade.grossPnlUsdt) }}</td>
                  <td :class="tone(trade.netPnlUsdt)">{{ signedAmount(trade.netPnlUsdt) }}</td>
                  <td>{{ ratio(trade.netReturnPct) }}</td>
                  <td>{{ trade.stopWidened ? '扩大' : '未扩大' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </section>

      <section id="q43" class="panel block" aria-label="Q43 机会队列">
        <div class="section-head">
          <div><span class="q">Q43</span><h3>机会队列 · 缓存 0 入选，夹具验证替换</h3></div>
          <div class="chips"><span class="local-only">当前市场状态未知</span><span>0 入选 / 8 拒绝</span><span>禁止发单</span></div>
        </div>
        <div class="metric-grid">
          <article><small>缓存当前状态</small><strong class="loss">未知 / null</strong><span>{{ report.q43OpportunityQueue.cachedCandidates.currentRegimeAuthority }}</span></article>
          <article><small>缓存入选 / 拒绝</small><strong>{{ report.q43OpportunityQueue.cachedCandidates.selectedCount }} / {{ report.q43OpportunityQueue.cachedCandidates.rejectedCount }}</strong><span>8 个缓存机会均不可执行、不新鲜、证据未核验</span></article>
          <article><small>夹具入选</small><strong class="gain">1 <em>{{ report.q43OpportunityQueue.offlineFixture.decision.selected[0].opportunityId }}</em></strong><span>当前市场状态仅在夹具中为 trend</span></article>
          <article><small>夹具被替换 / 拒绝</small><strong>{{ report.q43OpportunityQueue.offlineFixture.decision.displaced.length }} / {{ report.q43OpportunityQueue.offlineFixture.decision.rejected.length }}</strong><span>现金流上限阻断低位机会，未核验机会直接拒绝</span></article>
        </div>
        <p class="formula-line">{{ report.q43OpportunityQueue.cachedCandidates.decision.valueFormula }}</p>
        <div class="scroll queue-table" tabindex="0" aria-label="Q43 缓存机会队列">
          <table>
            <thead><tr><th>机会 ID</th><th>品种 / 方向</th><th>状态</th><th>可执行</th><th>数据新鲜</th><th>证据核验</th><th>期望净额</th><th>不确定额</th><th>风险调整净额</th><th>拒绝 / 阻断原因</th></tr></thead>
            <tbody>
              <tr v-for="record in report.q43OpportunityQueue.cachedCandidates.decision.rejected" :key="record.opportunityId">
                <th scope="row"><code>{{ record.opportunityId }}</code></th>
                <td>{{ record.opportunityId.split(':')[1] }}</td>
                <td><span class="bad">{{ record.status }}</span></td>
                <td>否</td><td>否</td><td>否</td>
                <td :class="tone(record.riskAdjustedExpectedNetUsdt)">{{ signedAmount(record.riskAdjustedExpectedNetUsdt) }}</td>
                <td>—</td>
                <td :class="tone(record.incrementalAccountValueUsdt)">{{ signedAmount(record.incrementalAccountValueUsdt) }}</td>
                <td class="reason-cell">{{ record.reasons.map(reasonName).join(' / ') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="three-col fixture-order">
          <article class="decision-box fixture-box">
            <div class="card-head"><span class="tag ok">入选夹具</span><span>{{ report.q43OpportunityQueue.offlineFixture.provenance }}</span></div>
            <strong>{{ report.q43OpportunityQueue.offlineFixture.decision.selected[0].opportunityId }}</strong>
            <span>{{ report.q43OpportunityQueue.offlineFixture.decision.selected[0].position.symbol }} · {{ sideName(report.q43OpportunityQueue.offlineFixture.decision.selected[0].position.side) }} · 名义 {{ amount(report.q43OpportunityQueue.offlineFixture.decision.selected[0].position.notionalUsdt, 0) }}</span>
            <p>增量账户价值 {{ amount(report.q43OpportunityQueue.offlineFixture.decision.selected[0].incrementalAccountValueUsdt, 3) }} USDT</p>
          </article>
          <article class="decision-box">
            <div class="card-head"><span class="tag warning">替换夹具</span><span>rank 2</span></div>
            <strong>{{ report.q43OpportunityQueue.offlineFixture.decision.displaced[0].opportunityId }}</strong>
            <span>被 {{ report.q43OpportunityQueue.offlineFixture.decision.displaced[0].displacedBy.join(' / ') }} 替换</span>
            <p>{{ report.q43OpportunityQueue.offlineFixture.decision.displaced[0].reasons.map(reasonName).join(' / ') }}</p>
          </article>
          <article class="decision-box">
            <div class="card-head"><span class="tag bad">拒绝夹具</span><span>not_executable</span></div>
            <strong>{{ report.q43OpportunityQueue.offlineFixture.decision.rejected[0].opportunityId }}</strong>
            <span>expectedNet {{ signedAmount(report.q43OpportunityQueue.offlineFixture.decision.rejected[0].riskAdjustedExpectedNetUsdt) }}</span>
            <p>{{ report.q43OpportunityQueue.offlineFixture.decision.rejected[0].reasons.map(reasonName).join(' / ') }}</p>
          </article>
        </div>
      </section>

      <section id="q44" class="panel block" aria-label="Q44 正式晋级门禁">
        <div class="section-head">
          <div><span class="q">Q44</span><h3>六阶段晋级门禁 · 零正式晋级</h3></div>
          <div class="chips"><span class="local-only">正式证据缺失</span><span>highestStage = null</span><span>promotion = false</span></div>
        </div>
        <div class="metric-grid">
          <article><small>请求阶段</small><strong>{{ report.q44Promotion.requestedStage }}</strong><span>最高通过阶段 {{ stageName(report.q44Promotion.highestStage) }}</span></article>
          <article><small>正式证据</small><strong class="loss">不存在</strong><span>formalEvidencePresent = 否</span></article>
          <article><small>Round 3 晋级</small><strong class="loss">{{ report.q44Promotion.roundThreePromotedCandidates.length }} 个</strong><span>roundThreePromotion = 否</span></article>
          <article><small>评审门</small><strong>0 / {{ report.q44Promotion.reviewGates.length }}</strong><span>十项复核门均未通过</span></article>
        </div>
        <div class="two-col">
          <div>
            <div class="subhead"><div><span class="q">Q44</span><h4>六个不可跳过阶段</h4></div></div>
            <div class="stage-grid">
              <article v-for="stage in report.q44Promotion.cachedEvidenceAssessment.stages" :key="stage.stage">
                <div><b>{{ stage.stage }}</b><span class="tag bad">未通过</span></div>
                <small>证据存在 {{ boolName(stage.evidencePresent) }} · 完整 {{ boolName(stage.evidenceComplete) }}</small>
                <p>缺检查 {{ stage.missingChecks.length }} · 缺指标 {{ stage.missingMetrics.length }} · 缺详情 {{ stage.missingDetails.length }}</p>
                <code>{{ stage.reasons.join(' / ') }}</code>
              </article>
            </div>
          </div>
          <aside>
            <h4>十项人工与证据复核门</h4>
            <div class="gate-grid">
              <span v-for="gate in report.q44Promotion.cachedEvidenceAssessment.reviewGates" :key="gate.gateId">
                <b>{{ gate.gateId }}</b><small>{{ gate.stage }} · 未通过</small>
              </span>
            </div>
          </aside>
        </div>
        <div class="local-banner">
          <strong>evaluatorSelfCheckFixture 仅用于测试评估器：</strong>
          六阶段全过、十项门全过且最高到 L5，但 provenance = {{ report.q44Promotion.evaluatorSelfCheckFixture.provenance }}，
          notPromotionEvidence = {{ boolName(report.q44Promotion.evaluatorSelfCheckFixture.notPromotionEvidence) }}。这不是正式晋级证据。
        </div>
      </section>

      <section id="q45" class="panel block" aria-label="Q45 审计与对账">
        <div class="section-head">
          <div><span class="q">Q45</span><h3>权益、成交、费用与流水对账 · 模拟器不等于账户</h3></div>
          <div class="chips"><span class="local-only">真实账户 null / 不可用</span><span>模拟器 {{ auditResult.status }}</span><span>缺失来源阻断</span></div>
        </div>
        <div class="boundary-strip">
          <article>
            <div class="card-head"><b>真实交易所账户</b><span class="tag bad">未核验</span></div>
            <strong class="loss">source / account / metrics / strategies = null</strong>
            <p>available = {{ boolName(report.q45Audit.actualExchangeAccount.available) }} · verified = {{ boolName(report.q45Audit.actualExchangeAccount.verified) }} · riskAllowed = {{ boolName(report.q45Audit.actualExchangeAccount.riskAllowed) }}</p>
            <p>{{ report.q45Audit.actualExchangeAccount.reason }}</p>
          </article>
          <article class="fixture-box">
            <div class="card-head"><b>确定性离线模拟器</b><span class="tag warning">非实盘证据</span></div>
            <strong>{{ auditResult.status }} · {{ report.q45Audit.offlineSimulatorFixture.fixtureMode }}</strong>
            <p>provenance = {{ report.q45Audit.offlineSimulatorFixture.provenance }} · fixtureRawFileSha256 = null · fixtureDigest {{ report.q45Audit.offlineSimulatorFixture.fixtureDigest }}</p>
          </article>
        </div>
        <div class="metric-grid">
          <article><small>夹具账户交易净额</small><strong>{{ signedAmount(auditResult.account.tradingNet, 2) }} USDT</strong><span>期初 {{ amount(auditResult.account.startingEquity, 2) }} + 入金 {{ amount(auditResult.account.netDeposits, 2) }} + 其他现金流 {{ amount(auditResult.account.otherNetCashFlows, 2) }}</span></article>
          <article><small>期初 / 可用余额 / 占用</small><strong>{{ amount(auditResult.account.endingEquity, 2) }} / {{ amount(auditResult.account.availableBalance, 2) }} / {{ amount(auditResult.account.marginUsed, 2) }}</strong><span>期末权益 / 可用余额 / 占用保证金 USDT</span></article>
          <article><small>归因与账单差额</small><strong class="gain">0.00 / 0.00</strong><span>unexplainedDifference = {{ auditResult.attribution.unexplainedDifference }} · billVsAttributionDifference = {{ auditResult.attribution.billVsAttributionDifference }}</span></article>
          <article><small>未结算资金费</small><strong>{{ signedAmount(auditResult.unsettledFunding.amount, 2) }} USDT</strong><span>{{ auditResult.unsettledFunding.count }} 笔 · 完整来源标记均为真</span></article>
        </div>
        <div class="two-col">
          <div>
            <div class="subhead"><div><span class="q">Q45</span><h4>模拟器分产品侧审计</h4></div></div>
            <div class="scroll" tabindex="0" aria-label="Q45 模拟器产品侧审计">
              <table>
                <thead><tr><th>产品 / 方向</th><th>实际净额</th><th>期末未实现</th><th>已结算资金费</th><th>开仓费</th><th>平仓费</th><th>滑点双扣检查</th><th>开平数量</th></tr></thead>
                <tbody>
                  <tr v-for="(metric, key) in auditResult.metrics" :key="key">
                    <th scope="row">{{ key }}</th>
                    <td>{{ signedAmount(metric.actualNet) }}</td>
                    <td>{{ signedAmount(metric.unrealizedPnl) }}</td>
                    <td>{{ signedAmount(metric.settledFunding) }}</td>
                    <td>{{ amount(metric.openingFees) }}</td><td>{{ amount(metric.closingFees) }}</td>
                    <td><span class="ok">{{ metric.slippage.doubleDeductionInvariant ? '只扣一次 · 通过' : '失败' }}</span></td>
                    <td>{{ compact(metric.openQuantity) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
          <aside>
            <h4>滑点与流水不变量</h4>
            <dl class="ledger">
              <dt>参考毛利</dt><dd>{{ amount(auditResult.slippage.referenceGrossPnl) }}</dd>
              <dt>滑点成本</dt><dd>{{ amount(auditResult.slippage.cost) }}</dd>
              <dt>参考净额（单次扣减）</dt><dd>{{ amount(auditResult.slippage.referenceNetAfterSlippageOnce) }}</dd>
              <dt>实际净额</dt><dd>{{ amount(auditResult.slippage.actualNet) }}</dd>
              <dt>再次扣参考滑点</dt><dd class="ok">{{ boolName(auditResult.slippage.actualNetDeductsReferenceSlippageAgain) }}</dd>
              <dt>双扣不变量</dt><dd class="ok">{{ auditResult.slippage.doubleDeductionInvariant ? '通过' : '失败' }}</dd>
              <dt>假设流水差额</dt><dd>{{ auditResult.attribution.billExplainedTradingNet }} / {{ auditResult.attribution.accountTradingNet }}</dd>
            </dl>
            <div class="reason-tags">
              <span v-for="(value, key) in auditResult.invariants" :key="key">{{ key }} · <b :class="value ? 'ok' : 'bad'">{{ boolName(value) }}</b></span>
            </div>
          </aside>
        </div>
        <div class="two-col">
          <article class="decision-box">
            <div class="card-head"><b>缺来源失败关闭夹具</b><span class="tag bad">{{ report.q45Audit.missingSourceFailClosedFixture.status }}</span></div>
            <p>移除来源 {{ report.q45Audit.missingSourceFailClosedFixture.removedSource }} 后，dataComplete = 否、riskAllowed = 否、unrealizedPnlNull = 是。</p>
            <div class="reason-tags"><span v-for="blocker in report.q45Audit.missingSourceFailClosedFixture.riskBlockers" :key="blocker"><code>{{ blocker }}</code></span></div>
          </article>
          <article class="decision-box">
            <div class="card-head"><b>执行账本空边界</b><span class="tag bad">newRiskAllowed = false</span></div>
            <p>schema {{ report.q45Audit.executionLedgerBoundary.schemaVersion }} · account = null · availableMargin = 未知 / null · riskBlockers = {{ report.q45Audit.executionLedgerBoundary.riskBlockers.join(' / ') }}。</p>
            <code class="digest">{{ report.q45Audit.executionLedgerBoundary.stateDigest }}</code>
          </article>
        </div>
      </section>

      <section id="q46" class="panel block" aria-label="Q46 固定与复利风险基数">
        <div class="section-head">
          <div><span class="q">Q46</span><h3>固定风险与复利风险 · 只用已结算对账权益</h3></div>
          <div class="chips"><span class="local-only">模型派生对账夹具</span><span>真实对账未知</span><span>杠杆与上限不变</span></div>
        </div>
        <p class="formula-line">{{ report.q46Compounding.formula }}</p>
        <div class="two-col">
          <article class="path-card">
            <div class="card-head"><b>固定 200 USDT 风险基数</b><span>profile {{ report.q46Compounding.fixedPath.profile }}</span></div>
            <strong :class="tone(report.q46Compounding.fixedPath.finalRealizedEquityUsdt)">{{ amount(report.q46Compounding.fixedPath.finalRealizedEquityUsdt, 2) }} USDT</strong>
            <dl class="ledger">
              <dt>最终风险基数</dt><dd>{{ amount(report.q46Compounding.fixedPath.finalRiskBasisUsdt, 2) }}</dd>
              <dt>累计已结算净额</dt><dd>{{ signedAmount(report.q46Compounding.fixedPath.totalSettledPnlUsdt, 2) }}</dd>
              <dt>最大回撤</dt><dd>{{ amount(report.q46Compounding.fixedPath.maxDrawdownUsdt, 2) }} ({{ ratio(report.q46Compounding.fixedPath.maxDrawdownPct) }})</dd>
              <dt>最大名义 / 风险预算</dt><dd>{{ amount(report.q46Compounding.fixedPath.maximumNotionalUsdt, 2) }} / {{ amount(report.q46Compounding.fixedPath.maximumRiskBudgetUsdt, 2) }}</dd>
              <dt>末状态 / 决策数</dt><dd>{{ levelName(report.q46Compounding.fixedPath.finalCircuitLevel) }} · {{ report.q46Compounding.fixedPath.decisionCount }}</dd>
              <dt>上限保持 / 杠杆不变</dt><dd class="ok">{{ boolName(report.q46Compounding.fixedPath.allCapsPreserved) }} / {{ boolName(report.q46Compounding.fixedPath.leverageUnchanged) }}</dd>
            </dl>
          </article>
          <article class="path-card">
            <div class="card-head"><b>已对账已结算权益复利</b><span>profile {{ report.q46Compounding.compoundPath.profile }}</span></div>
            <strong :class="tone(report.q46Compounding.compoundPath.finalRealizedEquityUsdt)">{{ amount(report.q46Compounding.compoundPath.finalRealizedEquityUsdt, 2) }} USDT</strong>
            <dl class="ledger">
              <dt>最终风险基数</dt><dd>{{ amount(report.q46Compounding.compoundPath.finalRiskBasisUsdt, 2) }}</dd>
              <dt>累计已结算净额</dt><dd>{{ signedAmount(report.q46Compounding.compoundPath.totalSettledPnlUsdt, 2) }}</dd>
              <dt>最大回撤</dt><dd>{{ amount(report.q46Compounding.compoundPath.maxDrawdownUsdt, 2) }} ({{ ratio(report.q46Compounding.compoundPath.maxDrawdownPct) }})</dd>
              <dt>最大名义 / 风险预算</dt><dd>{{ amount(report.q46Compounding.compoundPath.maximumNotionalUsdt, 2) }} / {{ amount(report.q46Compounding.compoundPath.maximumRiskBudgetUsdt, 2) }}</dd>
              <dt>末状态 / 决策数</dt><dd>{{ levelName(report.q46Compounding.compoundPath.finalCircuitLevel) }} · {{ report.q46Compounding.compoundPath.decisionCount }}</dd>
              <dt>上限保持 / 杠杆不变</dt><dd class="ok">{{ boolName(report.q46Compounding.compoundPath.allCapsPreserved) }} / {{ boolName(report.q46Compounding.compoundPath.leverageUnchanged) }}</dd>
            </dl>
          </article>
        </div>
        <div class="delta-banner">
          <span>复利减固定期末权益</span>
          <strong :class="tone(report.q46Compounding.compoundMinusFixedFinalEquityUsdt)">{{ signedAmount(report.q46Compounding.compoundMinusFixedFinalEquityUsdt, 3) }} USDT</strong>
          <small>两条路径均为离线亏损样例；回撤熔断已应用，不以正差额推断未来盈利。</small>
        </div>
        <div class="three-col">
          <article class="decision-box bad-card">
            <div class="card-head"><b>交易所对账未知夹具</b><span class="tag bad">0 笔成交</span></div>
            <strong class="loss">{{ report.q46Compounding.exchangeFailClosedScenario.reconciliationStatus }} · 全部阻断</strong>
            <p>固定路径与复利路径各 {{ report.q46Compounding.exchangeFailClosedScenario.signalCount }} 个决策，原因均为 {{ reasonName('reconciliation_unknown') }}；tradesTaken = {{ report.q46Compounding.exchangeFailClosedScenario.tradesTaken }}。</p>
          </article>
          <article class="decision-box fixture-box">
            <div class="card-head"><b>已结算基数示例</b><span class="tag warning">模型派生</span></div>
            <strong>{{ amount(report.q46Compounding.settledRiskBasisExample.riskBasisUsdt, 2) }} USDT</strong>
            <p>初始 200 + {{ report.q46Compounding.settledRiskBasisExample.settledPnlTradeCount }} 笔已结算损益；provenance = {{ report.q46Compounding.settledRiskBasisExample.provenance }}。</p>
          </article>
          <article class="decision-box fixture-box">
            <div class="card-head"><b>忽略浮动与入金边界</b><span class="tag warning">离线夹具</span></div>
            <strong>风险基数不变</strong>
            <p>注入未实现 {{ amount(report.q46Compounding.ignoredFlowBoundaryFixture.unrealizedPnlUsdt, 0) }} 与净入金 {{ amount(report.q46Compounding.ignoredFlowBoundaryFixture.netDepositUsdt, 0) }} 后，风险基数仍为 {{ amount(report.q46Compounding.ignoredFlowBoundaryFixture.riskBasisUsdt, 2) }}。</p>
          </article>
        </div>
        <div class="local-banner">
          <strong>交易所复利对账仍未验证：</strong>
          inputs.exchangeReconciliationAvailable = 否；浮动盈亏与净入金占位均为 0 且 exchangeValuesKnown = 否；live 模式自动扩张保护夹具阻断新增预算，
          automaticExpansionBlocked = {{ boolName(report.q46Compounding.liveExpansionGuardFixture.automaticExpansionBlocked) }}。
        </div>
      </section>

      <section class="panel block sources" aria-label="数据来源、摘要与限制">
        <div class="section-head">
          <div><span class="q">AUDIT</span><h3>数据来源、摘要与限制</h3></div>
          <div class="chips"><span>{{ report.data.source }}</span><span>verifiedFrames = 是</span><span>本地读取</span></div>
        </div>
        <div class="hash-grid">
          <div><small>报告 ID / fingerprint</small><code>{{ report.id }}</code></div>
          <div><small>Manifest</small><code>{{ report.manifest }}</code></div>
          <div><small>frames 文件 SHA-256</small><code>{{ report.data.framesFileSha256 }}</code></div>
          <div><small>frames 逻辑 SHA-256</small><code>{{ report.data.framesSha256 }}</code></div>
          <div><small>4H 基础 SHA-256</small><code>{{ report.data.baseSha256 }}</code></div>
          <div><small>Round 3 指纹</small><code>{{ report.data.roundThree.fingerprint }}</code></div>
        </div>
        <div class="scroll period-table" tabindex="0" aria-label="缓存周期快照">
          <table>
            <thead><tr><th>周期</th><th>根数</th><th>开始（北京时间）</th><th>结束（北京时间）</th><th>SHA-256</th></tr></thead>
            <tbody>
              <tr v-for="(period, frame) in report.data.periods" :key="frame">
                <th scope="row">{{ frame }}</th><td>{{ period.count }}</td>
                <td>{{ stamp(period.start) }}</td><td>{{ stamp(period.end) }}</td>
                <td><code>{{ period.sha256 }}</code></td>
              </tr>
            </tbody>
          </table>
        </div>
        <details open>
          <summary>离线边界与已知限制（{{ report.limitations.length }} 项）</summary>
          <ul><li v-for="limitation in report.limitations" :key="limitation">{{ limitation }}</li></ul>
        </details>
        <details>
          <summary>本地夹具清单（{{ report.summary.offlineFixturesUsed.length }} 项）</summary>
          <ul><li v-for="fixture in report.summary.offlineFixturesUsed" :key="fixture">{{ fixture }}</li></ul>
        </details>
        <details>
          <summary>数据审计限制（{{ report.data.limitations.length }} 项）</summary>
          <ul><li v-for="limitation in report.data.limitations" :key="limitation">{{ limitation }}</li></ul>
        </details>
        <p class="final-boundary">本页只读展示离线模型、缓存回放和确定性夹具；不新增仓位、不发送订单、不连接交易所、不修改正式晋级状态。</p>
      </section>
    </template>
  </section>
</template>

<style scoped>
.round-four{display:grid;grid-template-columns:minmax(0,1fr);gap:16px;min-width:0;container-type:inline-size;color:var(--ink);font-size:13px;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
.round-four *,.round-four *::before,.round-four *::after{box-sizing:border-box;min-width:0}
.round-four>header,.section-head,.subhead,.card-head,.chips,.qnav,.segmented{display:flex;align-items:center;flex-wrap:wrap;gap:8px 12px}
.round-four>header{align-items:center}
h2,h3,h4,h5,p,dl,dd,ul,pre{margin:0}
h2{font-size:20px}h2 small,h3 small,h4 small{color:var(--muted);font-weight:400}
h3{font-size:16px}h4{font-size:14px}h5{margin:10px 0 6px;font-size:12px;color:var(--muted);font-weight:600}
p,small,dt,li{font-size:12px;line-height:1.7;color:var(--muted);font-weight:400}
p{margin-top:6px}.stamp{margin-left:auto}
.badge{padding:4px 8px;border-radius:4px;background:var(--accent-soft);color:var(--accent)}
.block{padding:16px 20px}.lead{max-width:1120px}
.section-head{justify-content:space-between;margin-bottom:12px}
.section-head>div:first-child{display:grid;gap:2px}.section-head h3{margin:0}
.q{color:var(--accent);font:600 11px/1.4 var(--mono);letter-spacing:.2px}
.chips{gap:6px}.chips>span{padding:4px 8px;border:1px solid var(--line);border-radius:999px;background:var(--paper);color:var(--muted);font-size:11px}
.chips .local-only{border-color:color-mix(in srgb,var(--warning) 35%,var(--line));background:color-mix(in srgb,var(--warning) 8%,var(--surface));color:var(--warning);font-weight:600}
.note{max-width:65%;text-align:right}
.console{display:grid;grid-template-columns:minmax(145px,.7fr) minmax(260px,1.35fr) minmax(350px,1.55fr);gap:16px 24px;padding:18px 20px;background:var(--console);border-radius:7px;color:var(--surface);--muted:var(--console-muted)}
.console small,.console p{color:var(--console-muted)}
.console-lead,.console-decision{display:grid;align-content:start;gap:4px}
.console-lead strong{font:600 28px/1.1 var(--mono);color:var(--price-display)}
.console-lead em,.metric-grid em{font-style:normal;font-size:12px;font-weight:500}
.console-lead>span{font-size:12px;color:var(--console-muted)}
.console-decision h3{font-size:16px;line-height:1.45}.console-decision p{margin:0}
.console-metrics{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px 16px}
.console-metrics>div{padding-left:11px;border-left:1px solid var(--console-rule)}
.console-metrics dd{color:var(--surface);font-weight:600}.console-metrics dd small{font-size:10px}
.console-metrics .loss{color:var(--console-down)}.console-metrics .gain{color:var(--console-up)}
.console-foot{grid-column:1/-1;display:flex;flex-wrap:wrap;gap:6px 14px;padding-top:10px;margin:0;border-top:1px solid var(--console-rule)}
.console-foot span{font:10px/1.5 var(--mono);overflow-wrap:anywhere}
.boundary-banner{display:grid;grid-template-columns:minmax(0,1.2fr) minmax(270px,.8fr);gap:8px 16px;padding:13px 16px;border:1px solid color-mix(in srgb,var(--warning) 35%,var(--line));border-left:4px solid var(--warning);border-radius:7px;background:color-mix(in srgb,var(--warning) 7%,var(--surface))}
.boundary-banner>div:first-child{display:flex;align-items:center;gap:9px}.boundary-banner strong{font-size:14px}.boundary-banner p{margin:0;align-self:center}
.flag{display:inline-grid;place-items:center;min-width:34px;height:24px;padding:0 6px;border-radius:4px;background:var(--warning);color:white;font:700 11px var(--mono)}
.boundary-grid{grid-column:1/-1;display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px}
.boundary-grid span{padding:6px 8px;border:1px solid color-mix(in srgb,var(--warning) 22%,var(--line));border-radius:4px;background:var(--surface);color:var(--warning);font:10px/1.55 var(--mono);overflow-wrap:anywhere}
.qnav{position:sticky;top:68px;z-index:2;gap:4px;padding:7px;border:1px solid var(--line);border-radius:6px;background:color-mix(in srgb,var(--surface) 94%,transparent);box-shadow:var(--soft-shadow)}
.qnav a{padding:4px 7px;border-radius:4px;color:var(--muted);font-size:11px;white-space:nowrap}
.qnav a:hover{background:var(--accent-soft);color:var(--accent)}
.round-four>section[id]{scroll-margin-top:126px}
.metric-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px;margin:14px 0}
.metric-grid article{display:grid;gap:3px;padding:12px;border-top:3px solid var(--accent);border-radius:6px;background:var(--paper)}
.metric-grid strong{font-size:18px}.metric-grid span{color:var(--muted);font-size:11px;line-height:1.55}
.split{display:grid;grid-template-columns:minmax(0,1fr) minmax(300px,31%);gap:16px;align-items:start;margin-top:14px}
.two-col{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px;align-items:start;margin-top:12px}
.three-col{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:10px;margin-top:12px}
.subhead{justify-content:space-between;margin:16px 0 8px;padding-top:14px;border-top:1px solid var(--line)}
.subhead>div:first-child{display:flex;align-items:baseline;gap:7px}.subhead h4{margin:0}
.scroll{overflow-x:auto;max-width:100%;min-width:0}
table{width:100%;border-collapse:collapse;font-size:12px;white-space:nowrap;text-align:right}
th,td{padding:9px 7px;border-bottom:1px solid var(--line);vertical-align:top}
th{font-weight:500}thead th{color:var(--muted)}th:first-child{text-align:left}
tbody th{text-align:left;max-width:220px;white-space:normal}
tbody th button{display:block;width:100%;padding:0;border:0;background:none;color:var(--accent);font:inherit;text-align:left;cursor:pointer}
tbody th button:hover{text-decoration:underline}
.chosen,.chosen th{background:var(--accent-soft)}
.reason-cell{white-space:normal;min-width:150px;max-width:280px;text-align:left;color:var(--muted)}
aside{background:var(--paper);border-radius:6px;padding:13px;align-self:start}
aside p{margin-top:5px}
.ledger{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:5px 10px;margin:9px 0;padding:9px 0;border-block:1px solid var(--line-strong)}
.ledger dd{text-align:right;color:var(--ink)}
.ledger code,.digest{white-space:normal;overflow-wrap:anywhere;font:10px/1.55 var(--mono);color:var(--muted)}
.checkpoint-list{display:grid;gap:6px;margin-top:9px;padding-top:9px;border-top:1px solid var(--line)}
.checkpoint-list article{padding:8px 9px;border-radius:4px;background:var(--surface)}
.checkpoint-list article>div{display:flex;justify-content:space-between;gap:8px}
.checkpoint-list code{font:10px var(--mono);color:var(--muted)}
.checkpoint-list dl{display:grid;grid-template-columns:1fr auto;gap:2px 8px;margin-top:5px}
.checkpoint-list dd{text-align:right}
.card-grid{display:grid;gap:8px;margin-top:10px}.card-grid.five{grid-template-columns:repeat(5,minmax(0,1fr))}
.card-grid article{display:grid;align-content:start;gap:3px;padding:10px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}
.card-grid small{color:var(--accent);font-weight:600}.card-grid strong{font-size:12px}.card-grid p{margin:0}
.decision-box,.ledger-card,.portfolio-card,.path-card{padding:13px;border:1px solid var(--line);border-radius:6px;background:var(--surface)}
.decision-box{display:grid;gap:6px}
.decision-box>strong,.portfolio-card>strong,.path-card>strong{font:600 18px/1.35 var(--mono)}
.fixture-box{background:color-mix(in srgb,var(--warning) 6%,var(--surface));border-color:color-mix(in srgb,var(--warning) 30%,var(--line))}
.bad-card{border-color:color-mix(in srgb,var(--red) 30%,var(--line));background:color-mix(in srgb,var(--red) 4%,var(--surface))}
.ok-card{border-color:color-mix(in srgb,var(--green) 30%,var(--line));background:color-mix(in srgb,var(--green) 4%,var(--surface))}
.card-head{justify-content:space-between;margin-bottom:2px}.card-head b{font-size:13px}.card-head span:not(.tag){font-size:11px;color:var(--muted)}
.tag{display:inline-block;padding:2px 6px;border-radius:4px;font:600 10px/1.5 var(--mono)}
.tag.ok{background:var(--green-soft);color:var(--green)}.tag.bad{background:var(--red-soft);color:var(--red)}
.tag.warning{background:color-mix(in srgb,var(--warning) 10%,var(--surface));color:var(--warning)}
.figure-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px}
.figure-grid>div{display:grid;gap:2px;padding:8px;background:var(--paper);border-radius:4px}
.figure-grid b{font:600 12px var(--mono)}
.reason-tags{display:flex;flex-wrap:wrap;gap:5px}
.reason-tags>span{padding:4px 6px;border:1px solid var(--line);border-radius:4px;background:var(--paper);color:var(--muted);font-size:10px;line-height:1.5}
.reason-tags code{font:10px var(--mono);color:var(--faint)}
.ledger-card{background:var(--paper)}
.batch-strip,.threshold-grid,.policy-grid{display:grid;gap:7px;margin:10px 0}
.batch-strip{grid-template-columns:repeat(3,minmax(0,1fr))}
.batch-strip article,.threshold-grid article,.policy-grid>div{display:grid;gap:2px;padding:9px 10px;border:1px solid var(--line);border-radius:5px;background:var(--paper)}
.batch-strip small,.threshold-grid small,.policy-grid small{color:var(--accent);font-weight:600}
.batch-strip b,.threshold-grid strong,.policy-grid b{font-size:13px}
.threshold-grid{grid-template-columns:repeat(6,minmax(0,1fr))}.threshold-grid span{font-size:10px;color:var(--muted)}
.policy-grid{grid-template-columns:repeat(4,minmax(0,1fr))}.policy-grid span{font-size:10px;color:var(--muted)}
.formula-line{display:block;padding:9px 11px;margin:9px 0;background:var(--console);color:var(--console-muted);border-radius:5px;font:11px/1.65 var(--mono);white-space:normal}
.pair-list{display:grid;gap:4px}.pair-list>div{display:flex;justify-content:space-between;gap:8px;padding:5px 7px;background:var(--surface);border-radius:4px}
.pair-list span{font:10px var(--mono);color:var(--muted)}.pair-list b{font-size:11px}
.signal-strip{display:flex;flex-wrap:wrap;gap:5px;margin-top:10px}
.signal-strip span{padding:4px 7px;border-radius:4px;background:var(--paper);color:var(--muted);font:10px/1.5 var(--mono);overflow-wrap:anywhere}
.boundary-table{margin-top:12px}
.level-counts{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:5px;margin-top:8px}
.level-counts span{display:flex;justify-content:space-between;gap:6px;padding:5px 7px;border-radius:4px;background:var(--surface);font-size:10px;color:var(--muted)}
.transition-list{display:grid;gap:4px;max-height:260px;overflow:auto}
.transition-list>div{display:grid;grid-template-columns:minmax(120px,.7fr) minmax(80px,.5fr) minmax(0,1.3fr);gap:8px;padding:6px 8px;border-radius:4px;background:var(--surface)}
.transition-list span{font:10px var(--mono);color:var(--muted)}.transition-list b{font-size:11px}.transition-list small{font-size:10px}
.fault-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:5px}
.fault-grid span{display:flex;justify-content:space-between;gap:6px;padding:6px 8px;border-radius:4px;background:var(--paper);font-size:11px;color:var(--muted)}
.fault-grid b{color:var(--red)}.compact-ledger{margin-top:9px}
.segmented{gap:4px;margin:10px 0;padding:4px;border-radius:6px;background:var(--paper);width:fit-content;max-width:100%}
.segmented button{padding:6px 9px;border:1px solid var(--line);border-radius:4px;background:var(--surface);color:var(--muted);font:inherit;font-size:11px;cursor:pointer}
.segmented button[aria-pressed=true]{border-color:var(--accent);background:var(--accent);color:white}
.exit-layout aside>strong{display:block;margin:5px 0;font:600 21px var(--mono)}
.trade-details{margin-top:12px;padding-top:10px;border-top:1px solid var(--line)}
.trade-details summary{cursor:pointer;font-size:13px;font-weight:600}
.trade-details .scroll{margin-top:8px}
.queue-table table{min-width:1120px}.fixture-order{margin-top:10px}
.stage-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:7px}
.stage-grid article{display:grid;gap:3px;padding:9px;border:1px solid var(--line);border-radius:5px;background:var(--paper)}
.stage-grid article>div{display:flex;justify-content:space-between;gap:8px}
.stage-grid b{font:600 13px var(--mono)}
.stage-grid code{font:10px/1.5 var(--mono);color:var(--red);white-space:normal}
.gate-grid{display:grid;gap:5px}
.gate-grid>span{display:grid;gap:1px;padding:6px 8px;background:var(--surface);border-radius:4px}
.gate-grid b{font:11px var(--mono)}.gate-grid small{font-size:10px}
.local-banner{padding:10px 12px;margin-top:12px;border-left:3px solid var(--warning);border-radius:0 4px 4px 0;background:color-mix(in srgb,var(--warning) 8%,var(--surface));color:var(--warning);font-size:12px;line-height:1.7}
.boundary-strip{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin:10px 0}
.boundary-strip article{display:grid;gap:4px;padding:12px;border:1px solid color-mix(in srgb,var(--red) 28%,var(--line));border-radius:6px;background:var(--red-soft)}
.boundary-strip article.fixture-box{border-color:color-mix(in srgb,var(--warning) 32%,var(--line));background:color-mix(in srgb,var(--warning) 6%,var(--surface))}
.boundary-strip strong{font-size:13px}
.delta-banner{display:flex;align-items:center;flex-wrap:wrap;gap:6px 12px;padding:11px 13px;margin-top:12px;border:1px solid color-mix(in srgb,var(--accent) 30%,var(--line));border-radius:6px;background:var(--accent-soft)}
.delta-banner span{font-size:12px;color:var(--muted)}.delta-banner strong{font:600 18px var(--mono)}
.delta-banner small{flex:1;min-width:220px}
.path-card{background:var(--paper)}
.sources .hash-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:7px;margin:10px 0}
.hash-grid>div{display:grid;gap:2px;padding:8px 9px;border-radius:5px;background:var(--paper)}
.hash-grid code{font:10px/1.55 var(--mono);color:var(--muted);overflow-wrap:anywhere}
.period-table{margin:10px 0}.period-table code{font:10px var(--mono);color:var(--muted)}
.sources details{margin-top:9px;padding:10px 12px;border:1px solid var(--line);border-radius:5px;background:var(--paper)}
.sources summary{cursor:pointer;font-size:13px;font-weight:600}
.sources ul{margin:7px 0 0;padding-left:19px}.sources li{margin:3px 0}
.final-boundary{padding:9px 11px;border-left:3px solid var(--warning);background:color-mix(in srgb,var(--warning) 7%,var(--surface));color:var(--warning);font-weight:500}
.gain{color:var(--green)}.loss{color:var(--red)}.ok{color:var(--green);font-weight:600}.bad{color:var(--red);font-weight:600}
@container (max-width:1220px){
  .console{grid-template-columns:minmax(140px,.6fr) minmax(0,1.4fr)}.console-metrics{grid-column:1/-1}
  .metric-grid,.threshold-grid{grid-template-columns:repeat(3,minmax(0,1fr))}
  .card-grid.five{grid-template-columns:repeat(3,minmax(0,1fr))}
}
@container (max-width:900px){
  .boundary-banner,.split,.two-col,.boundary-strip{grid-template-columns:minmax(0,1fr)}
  .three-col{grid-template-columns:repeat(2,minmax(0,1fr))}
  .boundary-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
  .note{max-width:none;text-align:left;width:100%}
  .subhead>.note{width:auto;text-align:right}
  .threshold-grid,.policy-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
  .qnav{position:static}
}
@container (max-width:680px){
  .stamp{margin-left:0}.console{grid-template-columns:minmax(0,1fr);padding:14px}
  .console-metrics,.metric-grid,.three-col,.boundary-grid,.threshold-grid,.policy-grid,.card-grid.five{grid-template-columns:minmax(0,1fr)}
  .block{padding:13px}.boundary-banner{padding:12px}.figure-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
  .stage-grid{grid-template-columns:minmax(0,1fr)}.hash-grid{grid-template-columns:minmax(0,1fr)}
  .subhead>.note{flex-basis:100%;text-align:left}.section-head{align-items:flex-start}
  .qnav{gap:3px;padding:5px}.qnav a{font-size:10px}
  .level-counts{grid-template-columns:repeat(2,minmax(0,1fr))}
  .transition-list>div{grid-template-columns:minmax(0,1fr)}
  .ledger{grid-template-columns:minmax(0,1fr)}.ledger dd{text-align:left}
  .segmented{width:100%}.segmented button{flex:1 1 calc(50% - 4px)}
}
@container (max-width:380px){
  .boundary-grid,.figure-grid,.fault-grid,.level-counts,.pair-grid{grid-template-columns:minmax(0,1fr)}
  .console-metrics{grid-template-columns:minmax(0,1fr)}
}
</style>
