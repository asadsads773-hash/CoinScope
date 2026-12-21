// Shared strict validator for Round 5 offline reports.
const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const text = value => typeof value === 'string' && value.trim().length > 0
const boolean = value => typeof value === 'boolean'
export const finite = Number.isFinite
const count = value => Number.isSafeInteger(value) && value >= 0
const positiveCount = value => Number.isSafeInteger(value) && value > 0
export const positive = value => finite(value) && value > 0
const nonnegative = value => finite(value) && value >= 0
const nullableNumber = value => value === null || finite(value)
const hash = value => typeof value === 'string' && /^[a-f0-9]{64}$/i.test(value)
export const iso = value => text(value) && Number.isFinite(Date.parse(value))
export const timestamp = value => (count(value) && value > 0 || positive(value)) && Number.isFinite(new Date(value).getTime())
const strings = value => Array.isArray(value) && value.every(text)
const exact = (value, expected) => Array.isArray(value) && Array.isArray(expected) &&
  value.length === expected.length &&
  expected.every((item, index) => value[index] === item)
const sameJson = (left, right) => JSON.stringify(left) === JSON.stringify(right)
const sameSet = (value, expected) => Array.isArray(value) && Array.isArray(expected) &&
  value.length === expected.length &&
  [...value].sort().join('\u0000') === [...expected].sort().join('\u0000')
const keysExact = (value, expected) => isObject(value) && sameSet(Object.keys(value), expected)
const pairs = value => Array.isArray(value) && value.every(item =>
  Array.isArray(item) && item.length === 2 && text(item[0]) && finite(item[1]))
const near = (left, right, tolerance = 1e-8) => finite(left) && finite(right) &&
  Math.abs(left - right) <= tolerance
const allTrue = value => isObject(value) && Object.values(value).every(item => item === true)
const stringsUnique = value => strings(value) && new Set(value).size === value.length

function hasDenseArrays(value, seen = new Set()) {
  if (value === null || typeof value !== 'object' || seen.has(value)) return true
  seen.add(value)
  if (Array.isArray(value)) {
    for (let index = 0; index < value.length; index += 1) {
      if (!Object.hasOwn(value, index) || !hasDenseArrays(value[index], seen)) return false
    }
    return true
  }
  return Object.values(value).every(item => hasDenseArrays(item, seen))
}

const permissions = {
  aiOverride: false, database: false, externalNotifications: false, live: false,
  network: false, orders: false, riskExecution: false, server: false,
}
const permissionKeys = Object.keys(permissions)
const qItems = Array.from({ length: 12 }, (_, index) => 'Q' + (47 + index))
const panelKeys = [
  'environment', 'serviceStatus', 'account', 'markets', 'strategyEvidence', 'waitReason',
  'positions', 'orders', 'fills', 'decisions', 'riskEvents', 'researchStatus',
]
export const environmentKeys = ['shadow', 'demo', 'real']
export const layerKeys = [
  'support', 'resistance', 'trend', 'entry_long', 'entry_short', 'actual_fill',
  'take_profit', 'stop_loss', 'position_cost', 'historical_close', 'risk_rejection', 'ai_analysis_time',
]
const defaultLayerKeys = ['support', 'resistance', 'entry_long', 'actual_fill', 'stop_loss']
const fixtureOnlyLayers = ['entry_short', 'take_profit', 'ai_analysis_time']
const incomeModesKeys = ['backtest', 'demo', 'live', 'shadow']
export const incomePeriodKeys = ['today', 'yesterday', 'week', 'month', 'cumulative']
const incomeMetricKeys = [
  'today', 'yesterday', 'week', 'month', 'cumulative', 'totalEquity', 'actualPrincipalReturn',
  'byProduct', 'bySide', 'funding', 'fees', 'executionDeviation', 'currentDrawdown', 'maxDrawdown',
  'longestLosingStreak', 'worstTrade', 'highestMarginUsed', 'riskBudgetUtilization',
  'adverseLossScenario', 'beijingCalendar', 'utcPreservation', 'settlementCycle', 'separateModes',
]
const aiStages = ['input', 'data_check', 'factor_calculation', 'backtest', 'out_of_sample', 'audit', 'output']
const reportCoverageKeys = [
  'pnl', 'capitalChange', 'fees', 'bestAndWorstTrade', 'strategyExpectationDeviation',
  'abnormalFills', 'protectionTriggers', 'newFactors', 'failedExperiments', 'strategyHealth',
  'followUpTasks', 'noTradeReason', 'aiSupplementWithinBudget',
]
const severityMap = {
  candidate_validated: 'normal', drawdown_circuit: 'emergency', insufficient_margin: 'emergency',
  leverage_mismatch: 'emergency', market_disconnect: 'emergency', operating_report_ready: 'normal',
  position_closed: 'important', position_opened: 'important', reconciliation_anomaly: 'emergency',
  stop_loss_hit: 'important', strategy_paused: 'important', take_profit_hit: 'important',
}
const severityRequirements = {
  emergency: ['leverage_mismatch', 'reconciliation_anomaly', 'market_disconnect', 'drawdown_circuit', 'insufficient_margin'],
  important: ['position_opened', 'position_closed', 'take_profit_hit', 'stop_loss_hit', 'strategy_paused'],
  normal: ['candidate_validated', 'operating_report_ready'],
}
const riskActions = [
  'pause_open', 'pause_research', 'cancel_unfilled_open_orders', 'close_long_only',
  'close_short_only', 'close_product', 'close_all_strategies', 'emergency_protect',
]
export const finalStateKeys = [
  'equityUnknown', 'partial', 'reduceOnlyViolation', 'unknown',
  'verifiedApplied', 'failed', 'missingEvidence', 'accountBindingMismatch',
  'environmentBindingMismatch', 'invalidCancelAllTraded', 'invalidCloseCancelled',
  'verifiedCancelAllowedNewRisk', 'excessiveCancelFill',
  'latencyFillWithVerifiedRereconciliation', 'latencyFillWithoutRereconciliation',
]
const healthSignals = [
  'market_collection', 'latest_candle', 'websocket', 'strategy_computation', 'reconciliation',
  'running_strategies', 'research_queue', 'ai_service', 'cpu', 'memory', 'disk',
  'successful_backup', 'version', 'restarts_and_exceptions',
]
const visualChecks = [
  'brand', 'primaryNavigation', 'collapsibleMenu', 'themes', 'responsive', 'charts',
  'tables', 'returns', 'stateSemantics', 'reducedCards', 'accessibility',
]

function validMetadata(report) {
  if (!isObject(report) || report.schemaVersion !== 'V12.5-round5-1' ||
      report.version !== 'V12.5' || report.round !== 5 || report.mode !== 'offline' ||
      report.promotion !== false || report.connectionAttemptedByRunner !== false ||
      !keysExact(report.permissions, permissionKeys) || !allTrue(Object.fromEntries(
        permissionKeys.map(key => [key, report.permissions[key] === false]))) ||
      !hash(report.id) || report.id !== report.fingerprint ||
      report.manifest !== `round5/runs/${report.id}/manifest.json` ||
      !strings(report.limitations) || report.limitations.length !== 15) return false
  return true
}

function validPanelList(list, expectedAvailable, expectedAll) {
  if (!isObject(list) || !Array.isArray(list.panels) || list.panels.length !== 12 ||
      list.panelCount !== 12 || !exact(list.panels.map(item => item?.key), panelKeys) ||
      list.availableCount !== expectedAvailable || list.allRequiredAvailable !== expectedAll) return false
  return list.panels.every(panel => isObject(panel) && text(panel.label) &&
    boolean(panel.available) && text(panel.state) &&
    (panel.available ? panel.reason === null : text(panel.reason))) &&
    list.panels.filter(panel => panel.available).length === expectedAvailable
}

function validQ47(q) {
  if (!isObject(q) || q.status !== 'offline_fixture_complete_live_operational_state_unverified' ||
      q.fixtureProvenance !== 'deterministic_offline_fixture_with_cached_round2_round3_market_evidence' ||
      !text(q.currentAvailabilityMeaning) ||
      !validPanelList(q.currentDataAvailability, 6, false) ||
      !validPanelList(q.fixtureCoverage, 12, true) ||
      !Array.isArray(q.currentUiDisplay) || q.currentUiDisplay.length !== 12 ||
      !exact(q.currentUiDisplay.map(item => item?.key), panelKeys) ||
      !q.currentUiDisplay.every(item => isObject(item) && text(item.label) &&
        boolean(item.present) && ['none', 'partial', 'complete'].includes(item.completeness) &&
        text(item.source) && (item.completeness === 'complete' ? item.gap === null : text(item.gap))) ||
      !isObject(q.currentUiSummary) || q.currentUiSummary.presentPanelCount !== 5 ||
      q.currentUiSummary.completePanelCount !== 0 || !text(q.currentUiSummary.source) ||
      q.currentUiDisplay.filter(item => item.present).length !== q.currentUiSummary.presentPanelCount ||
      q.currentUiDisplay.filter(item => item.completeness === 'complete').length !== q.currentUiSummary.completePanelCount ||
      !exact(q.liveUnknownFields, [
        'serviceHealth', 'exchangeEquity', 'todayAndCumulativeExchangeNetPnl', 'activeOrders',
        'historicalFills', 'runtimeRiskEvents', 'aiResearchTaskProgress',
      ]) || !strings(q.productionGaps) || q.productionGaps.length !== 4) return false
  const cached = q.cachedEvidence
  if (!isObject(cached) || !near(cached.dataAgeSecondsAtReport, 72000) ||
      !iso(cached.latest4HCloseUtc) || cached.marketPlanCount !== 4 ||
      cached.roundThreeDecisionCount !== 8 || !isObject(cached.roundThreeCostGate) ||
      cached.roundThreeCostGate.evaluated !== 8 || cached.roundThreeCostGate.passedBothGates !== 0 ||
      !isObject(cached.roundFourKeyResults) || cached.roundFourKeyResults.compoundingCapsPreserved !== true) return false
  const state = q.fixtureState
  if (!keysExact(state, [
    'account', 'decisions', 'environment', 'fills', 'markets', 'orders', 'positions',
    'researchStatus', 'riskEvents', 'serviceStatus', 'strategyEvidence', 'waitReason',
  ])) return false
  const account = state.account
  if (!isObject(account) || !positive(account.actualPrincipalUsdt) || !finite(account.equityUsdt) ||
      !finite(account.cumulativeNetPnlUsdt) || !finite(account.todayNetPnlUsdt) ||
      !nonnegative(account.currentDrawdownUsdt) ||
      !near(account.equityUsdt, account.actualPrincipalUsdt + account.cumulativeNetPnlUsdt)) return false
  if (!isObject(state.environment) || state.environment.active !== 'demo' ||
      state.environment.default !== true || state.environment.realMoney !== false ||
      !text(state.environment.label)) return false
  if (!Array.isArray(state.markets) || state.markets.length !== 4 ||
      !exact(state.markets.map(item => item?.symbol), ['BTC', 'XAU', 'QQQ', 'SPY']) ||
      !state.markets.every(market => isObject(market) && iso(market.asOfUtc) && text(market.pattern) &&
        text(market.trend) && text(market.side) && finite(market.sideNumeric) &&
        finite(market.score) && market.eligible === false && market.costGatePass === false)) return false
  if (!Array.isArray(state.decisions) || state.decisions.length !== 8 ||
      !state.decisions.every(item => isObject(item) && item.action === 'reject' &&
        text(item.decisionId) && text(item.provenance) && text(item.symbol) &&
        exact(item.reasons, ['cost_gate_rejected', 'portfolio_not_approved']))) return false
  if (!Array.isArray(state.orders) || state.orders.length !== 1 ||
      !Array.isArray(state.fills) || state.fills.length !== 1 ||
      !Array.isArray(state.positions) || state.positions.length !== 1 ||
      !Array.isArray(state.riskEvents) || state.riskEvents.length !== 1) return false
  const order = state.orders[0], fill = state.fills[0], position = state.positions[0], event = state.riskEvents[0]
  if (!isObject(order) || order.status !== 'open' || !text(order.orderId) ||
      !isObject(fill) || fill.orderId !== order.orderId || !positive(fill.price) || !positive(fill.quantity) ||
      !isObject(position) || position.strategyId !== 'fixture-strategy' || !positive(position.entryPrice) || !positive(position.contracts) ||
      !isObject(event) || event.level !== 'open_halted' || !text(event.reason)) return false
  if (!isObject(state.serviceStatus) || state.serviceStatus.overall !== 'UNKNOWN' ||
      state.serviceStatus.dataStatus !== 'STALE' || !near(state.serviceStatus.dataAgeSeconds, 72000) ||
      !text(state.serviceStatus.reason)) return false
  if (!isObject(state.strategyEvidence) || state.strategyEvidence.direction !== 'neutral' ||
      !isObject(state.strategyEvidence.riskBudget) ||
      state.strategyEvidence.riskBudget.usedUsdt !== null ||
      !positive(state.strategyEvidence.riskBudget.singleTradeUsdt) ||
      !positive(state.strategyEvidence.riskBudget.portfolioUsdt)) return false
  const wait = state.waitReason
  if (!isObject(wait) || wait.known !== true || !text(wait.summary) ||
      !Array.isArray(wait.perMarket) || wait.perMarket.length !== 4 ||
      !wait.perMarket.every(item => isObject(item) && text(item.symbol) &&
        text(item.side) && text(item.reason)) ||
      !isObject(wait.aiAnalysis) || wait.aiAnalysis.available !== false ||
      wait.aiAnalysis.manualPreviewOnly !== true) return false
  const research = state.researchStatus
  return isObject(research) && research.aiCalls === 0 && research.localSnapshotAvailable === true &&
    research.roundThreeReportAvailable === true && research.roundFourReportAvailable === true &&
    research.schedulerDaemonRunning === false
}

function validEnvironmentDecision(decision, expected) {
  if (!isObject(decision) || !keysExact(decision.policy, [
    'accountNamespace', 'demoOrders', 'environment', 'label', 'ledgerNamespace', 'realOrders',
    'requiresIndependentAuthorization', 'riskNamespace', 'shadowOrders',
  ])) return false
  const before = decision.sessionIdsBefore, after = decision.sessionIdsAfter
  return decision.currentEnvironment === expected.current &&
    decision.requestedEnvironment === expected.requested &&
    decision.activeEnvironment === expected.active && decision.allowed === expected.allowed &&
    decision.switched === expected.switched && decision.autoStarted === false &&
    decision.autoStopped === false && strings(decision.startedStrategyIds) &&
    decision.startedStrategyIds.length === 0 && strings(decision.stoppedStrategyIds) &&
    decision.stoppedStrategyIds.length === 0 && stringsUnique(before) && exact(before, after) &&
    exact(before, ['fixture-demo-session-1']) && decision.policy.environment === expected.active &&
    Array.isArray(decision.reasons) && decision.reasons.every(text) &&
    exact(decision.reasons, expected.reasons)
}

function validQ48(q) {
  if (!isObject(q) || q.status !== 'offline_environment_switch_state_machine_verified' ||
      q.environmentCount !== 3 || !exact(q.environmentOrder, environmentKeys) ||
      q.defaultEnvironment !== 'demo' || q.explicitStartSeparate !== true ||
      q.switchNeverStartsStrategy !== true || q.switchNeverChangesRunningSessions !== true ||
      !keysExact(q.policies, environmentKeys) || !strings(q.productionGaps) || q.productionGaps.length !== 3) return false
  const isolation = q.isolation
  if (!isObject(isolation) || !exact(isolation.accounts, environmentKeys) ||
      !exact(isolation.funds, environmentKeys) || !exact(isolation.ledgers, environmentKeys) ||
      !exact(isolation.orders, environmentKeys) || !exact(isolation.permissions, environmentKeys) ||
      !exact(isolation.risk, environmentKeys) || isolation.shadowCanSendExchangeOrders !== false ||
      isolation.demoCanSendRealOrders !== false || isolation.realRequiresIndependentAuthorization !== true) return false
  const policies = q.policies
  return isObject(policies.shadow) && isObject(policies.demo) && isObject(policies.real) &&
    policies.shadow.shadowOrders === false &&
    policies.shadow.demoOrders === false && policies.shadow.realOrders === false &&
    policies.shadow.requiresIndependentAuthorization === false &&
    policies.demo.demoOrders === true && policies.demo.realOrders === false &&
    policies.demo.shadowOrders === false && policies.demo.requiresIndependentAuthorization === false &&
    policies.real.realOrders === true && policies.real.demoOrders === false &&
    policies.real.shadowOrders === false && policies.real.requiresIndependentAuthorization === true &&
    isObject(q.cachedRuntimeEvidence) && q.cachedRuntimeEvidence.localSnapshotActive === false &&
      q.cachedRuntimeEvidence.realAccountVerified === false &&
      iso(q.cachedRuntimeEvidence.localSnapshotAtUtc) &&
    Array.isArray(q.switchScenarios) && q.switchScenarios.length === 6 &&
    validEnvironmentDecision(q.switchScenarios[0]?.decision, {
      current: 'demo', requested: 'demo', active: 'demo', allowed: true, switched: false, reasons: [],
    }) &&
    validEnvironmentDecision(q.switchScenarios[1]?.decision, {
      current: 'demo', requested: 'shadow', active: 'shadow', allowed: true, switched: true, reasons: [],
    }) &&
    validEnvironmentDecision(q.switchScenarios[2]?.decision, {
      current: 'shadow', requested: 'demo', active: 'demo', allowed: true, switched: true, reasons: [],
    }) &&
    validEnvironmentDecision(q.switchScenarios[3]?.decision, {
      current: 'demo', requested: 'real', active: 'demo', allowed: false, switched: false,
      reasons: ['real_independent_authorization_required'],
    }) &&
    validEnvironmentDecision(q.switchScenarios[4]?.decision, {
      current: 'demo', requested: 'real', active: 'demo', allowed: false, switched: false,
      reasons: ['trade_permission_required'],
    }) &&
    validEnvironmentDecision(q.switchScenarios[5]?.decision, {
      current: 'demo', requested: 'real', active: 'real', allowed: true, switched: true, reasons: [],
    })
}

function validQ49(q) {
  const cached = q?.cachedStrategy
  if (!isObject(q) || q.status !== 'offline_strategy_provenance_complete_live_order_history_unverified' ||
      q.liveOrderEvidenceAvailable !== false || !isObject(cached) ||
      cached.strategyId !== 'strategy:4h-region-legacy' || cached.version !== 'V12.2/legacy' ||
      !hash(cached.definitionDigest) || !hash(cached.evidenceDigest) ||
      !hash(cached.versionFingerprint) || !text(cached.name) || !text(cached.mechanism) ||
      !exact(cached.products, ['BTC', 'XAU', 'QQQ', 'SPY']) || !exact(cached.timeframes, ['4H']) ||
      !strings(cached.factors) || !strings(cached.entryRules) || !strings(cached.exitRules) ||
      !strings(cached.invalidationConditions) || !strings(cached.evidenceRefs) ||
      cached.evidenceRefs.length !== 4 || cached.demo !== null || cached.shadow !== null ||
      cached.live !== null || !Array.isArray(cached.positions) || cached.positions.length !== 0 ||
      !isObject(cached.backtest) || !isObject(cached.drawdown) ||
      !finite(cached.drawdown.stressFraction) || !finite(cached.drawdown.trainFraction) ||
      !finite(cached.drawdown.validationFraction) || !isObject(cached.outOfSample) ||
      cached.outOfSample.independentOutOfSample !== false ||
      cached.outOfSample.kind !== 'round2_internal_validation_not_independent_oos' ||
      !isObject(cached.promotionRecord) || cached.promotionRecord.approved !== false ||
      cached.promotionRecord.highestStage !== null ||
      !Array.isArray(cached.eliminationRecords) || cached.eliminationRecords.length !== 1 ||
      !cached.eliminationRecords.every(item => isObject(item) &&
        text(item.stage) && text(item.grade) && text(item.reason) && text(item.evidence))) return false
  const coverage = q.fieldCoverage
  if (!keysExact(coverage, [
    'backtestAndInternalOos', 'demo', 'drawdown', 'entryRules', 'exitRules', 'factors',
    'invalidation', 'live', 'mechanism', 'name', 'positions', 'productsAndTimeframes',
    'promotionAndElimination', 'shadow', 'version',
  ]) || !Object.values(coverage).every(value => ['cached', 'offline_fixture', 'unknown'].includes(value))) return false
  const fixture = q.orderTraceFixture
  const order = fixture?.order, trace = fixture?.trace
  if (!isObject(fixture) || fixture.provenance !== 'deterministic_offline_fixture_order_not_execution' ||
      !text(fixture.clickbackTarget) || !isObject(order) || !isObject(order.payload) ||
      !text(order.payload.environment) || !text(order.payload.symbol) ||
      !text(order.payload.side) || !positive(order.payload.quantity) ||
      !positive(order.payload.trigger) || !positive(order.payload.stop) ||
      !Array.isArray(order.payload.targets) || order.payload.targets.length === 0 ||
      !order.payload.targets.every(positive) ||
      !isObject(trace) || trace.traceable !== true || order.orderId !== 'fixture-order-001' ||
      trace.orderId !== order.orderId || trace.strategyId !== cached.strategyId ||
      order.strategyId !== cached.strategyId || trace.version !== cached.version ||
      order.version !== cached.version || trace.versionFingerprint !== cached.versionFingerprint ||
      trace.definitionDigest !== cached.definitionDigest || order.definitionDigest !== cached.definitionDigest ||
      trace.evidenceDigest !== cached.evidenceDigest || order.evidenceDigest !== cached.evidenceDigest ||
      trace.payloadDigest !== order.payloadDigest || !hash(order.payloadDigest) ||
      !strings(trace.evidenceRefs) || !exact(trace.evidenceRefs, cached.evidenceRefs) ||
      !iso(order.createdAt) || trace.createdAtUtc !== order.createdAt) return false
  const sensitivity = q.versionSensitivity
  return isObject(sensitivity) && sensitivity.definitionDigestChangesWithVersion === true &&
    sensitivity.evidenceDigestChangesWithEvidence === true &&
    sensitivity.sameStrategyIdAcrossVersions === true &&
    Array.isArray(q.invalidTraceFixtures) && q.invalidTraceFixtures.length === 3 &&
    q.invalidTraceFixtures.every(item => isObject(item) && item.rejected === true && text(item.name) && text(item.reason)) &&
    isObject(q.cachedCrossReportEvidence) && q.cachedCrossReportEvidence.roundFourPromotionApproved === false &&
    q.cachedCrossReportEvidence.roundFourHighestStage === null &&
    q.cachedCrossReportEvidence.roundThreeDecisions === 8 && text(q.productionGap)
}

function validDecisionTrace(trace, expectedAction, fullPlanIncluded) {
  const checkKeys = ['signal_triggered', 'data_fresh', 'evidence_verified', 'cost_coverage', 'risk_budget', 'trade_plan']
  if (!isObject(trace) || !Array.isArray(trace.checks) || trace.action !== expectedAction ||
      !exact(trace.checks.map(item => item?.key), checkKeys) ||
      !isObject(trace.input) || !hash(trace.inputDigest) || !hash(trace.traceDigest) ||
      !iso(trace.signalAtUtc) || !text(trace.decisionId) || !text(trace.symbol) ||
      ![-1, 1].includes(trace.side) || !nonnegative(trace.availableRiskUsdt) ||
      !near(trace.costCoverageUsdt, trace.input.costCoverageUsdt) ||
      !near(trace.minimumCostCoverageUsdt, 12) || !near(trace.requiredRiskUsdt, 1) ||
      !text(trace.summary)) return false
  if (!trace.checks.every(item => isObject(item) && text(item.key) && boolean(item.passed) &&
      (item.reason === null || text(item.reason)) && (boolean(item.required) || finite(item.required)))) return false
  if (!exact(trace.failedChecks, trace.checks.filter(item => !item.passed).map(item => item.key))) return false
  if (!Array.isArray(trace.pendingConditions)) return false
  if (!(fullPlanIncluded ? isObject(trace.tradePlan) : trace.tradePlan === null)) return false
  if ((trace.action === 'trade') !== (trace.executionAllowed === true)) return false
  if (trace.action === 'wait' && (!exact(trace.pendingConditions, trace.input.pendingConditions) ||
      trace.pendingConditions.length !== 2)) return false
  if (trace.action !== 'wait' && trace.pendingConditions.length !== 0) return false
  if (isObject(trace.tradePlan) && (!positive(trace.tradePlan.quantity) || !positive(trace.tradePlan.trigger) ||
      !positive(trace.tradePlan.stop) || !Array.isArray(trace.tradePlan.targets) ||
      trace.tradePlan.targets.length !== 2 || !exact(trace.tradePlan.exitRules, ['stop_loss', 'time_exit_12h', 'take_profit']))) return false
  return near(trace.minimumCostCoverageUsdt, trace.input.minimumCostCoverageUsdt) &&
    trace.input.triggered === (expectedAction === 'trade' || expectedAction === 'reject') &&
    trace.input.dataFresh === true && trace.input.evidenceVerified === true
}

function validQ50(q) {
  if (!isObject(q) || q.status !== 'offline_decision_contract_verified_live_order_trace_incomplete' ||
      q.liveDecisionHistoryAvailable !== false || !text(q.productionGap) ||
      !isObject(q.dynamicTextPolicy) || q.dynamicTextPolicy.aiMayGuessReasons !== false ||
      q.dynamicTextPolicy.fabricatedEventsAllowed !== false ||
      q.dynamicTextPolicy.fixedNarrativeAllowed !== false ||
      q.dynamicTextPolicy.summaryDerivedFromInputs !== true ||
      !isObject(q.historicalRecompute) || q.historicalRecompute.matchesStoredTrace !== true ||
      !hash(q.historicalRecompute.recomputedTraceDigest) ||
      !isObject(q.cachedCostGateSummary) || q.cachedCostGateSummary.evaluated !== 8 ||
      q.cachedCostGateSummary.passedBothGates !== 0 || q.cachedCostGateSummary.passedExpectedNet !== 1 ||
      q.cachedCostGateSummary.passedRiskAdjustedNet !== 0) return false
  if (!Array.isArray(q.cachedRoundThreeDecisions) || q.cachedRoundThreeDecisions.length !== 8 ||
      !q.cachedRoundThreeDecisions.every(item => isObject(item) && item.action === 'reject' &&
        item.approved === false && item.rawChecksAvailable === false && hash(item.decisionId) &&
        text(item.sourceId) && [-1, 1].includes(item.side) && text(item.symbol) &&
        exact(item.reasons, ['cost_gate_rejected', 'portfolio_not_approved']))) return false
  if (!Array.isArray(q.decisionFixtures) || q.decisionFixtures.length !== 3 ||
      !exact(q.decisionFixtures.map(item => item?.name), ['trade', 'wait', 'reject']) ||
      !validDecisionTrace(q.decisionFixtures[0]?.trace, 'trade', q.decisionFixtures[0]?.fullPlanIncluded === true) ||
      q.decisionFixtures[1]?.fullPlanIncluded !== false ||
      !validDecisionTrace(q.decisionFixtures[1]?.trace, 'wait', false) ||
      !validDecisionTrace(q.decisionFixtures[2]?.trace, 'reject', q.decisionFixtures[2]?.fullPlanIncluded === true)) return false
  const ai = q.aiAdvisoryFixture
  return isObject(ai) && ai.advisoryOnly === true && ai.canOverrideDecision === false &&
    ai.decisionUnchanged === true && ai.decisionId === q.decisionFixtures[1].trace.decisionId &&
    ai.canonicalTraceDigest === q.decisionFixtures[1].trace.traceDigest &&
    ai.canonicalTraceDigest === q.historicalRecompute.recomputedTraceDigest &&
    text(ai.provider) && text(ai.note)
}

function validMarkers(layer) {
  if (!isObject(layer) || !Array.isArray(layer.markers)) return false
  const cached = layer.markers.filter(marker => marker?.provenance === 'cached_evidence').length
  const fixture = layer.markers.filter(marker => marker?.provenance === 'deterministic_offline_fixture').length
  return cached === layer.cachedMarkerCount && fixture === layer.fixtureMarkerCount &&
    cached + fixture === layer.markerCount && layer.markers.length === layer.markerCount &&
    layer.availableFromCachedEvidence === (layer.cachedMarkerCount > 0) &&
    layer.supportsClickback === true &&
    layer.markers.every(marker => isObject(marker) && marker.layer === layer.key &&
      text(marker.id) && text(marker.symbol) &&
      (marker.price === undefined || marker.price === null || positive(marker.price)) &&
      (iso(marker.atUtc) || iso(marker.at)) && iso(marker.atUtc) &&
      ['cached_evidence', 'deterministic_offline_fixture'].includes(marker.provenance) &&
      strings(marker.evidenceRefs) && marker.evidenceRefs.length > 0 &&
      isObject(marker.evidence) && marker.evidence.finalPnlUsdt !== undefined &&
      nullableNumber(marker.evidence.finalPnlUsdt) && isObject(marker.evidence.factorSnapshot) &&
      Object.keys(marker.evidence.factorSnapshot).length > 0 &&
      isObject(marker.evidence.marketSnapshot) &&
      Object.keys(marker.evidence.marketSnapshot).length > 0 &&
      strings(marker.evidence.orderRefs) &&
      isObject(marker.stateAtMarker) && Object.keys(marker.stateAtMarker).length > 0 &&
      (layer.key !== 'actual_fill' || (marker.exchangeFill === false &&
        marker.fillClassification === 'historical_model_fill' &&
        marker.evidence.marketSnapshot.exchangeFill === false &&
        marker.evidence.marketSnapshot.fillClassification === 'historical_model_fill' &&
        text(marker.evidence.marketSnapshot.executionEvidence))) &&
      (!['support', 'resistance'].includes(layer.key) || (
        isObject(marker.zone) && positive(marker.zone.lower) &&
        marker.zone.lower < marker.zone.center && marker.zone.center < marker.zone.upper &&
        isObject(marker.zoneLevelSource) &&
        marker.zoneLevelSource.method === 'prior_6_4h_low_high_with_0.15_atr_band')))
}

function validQ51(q) {
  if (!isObject(q) || q.status !== 'offline_layer_contract_verified_marker_history_partial' ||
      q.liveTradeOverlayAvailable !== false || q.cachedMarkerCount !== 9 ||
      q.fixtureMarkerCount !== 3 || !exact(q.defaultEnabledLayers, defaultLayerKeys) ||
      !sameSet(q.layersWithoutCachedEvidence, fixtureOnlyLayers) ||
      !strings(q.productionGaps) || q.productionGaps.length !== 4 ||
      !isObject(q.matrix) || q.matrix.allMarkersCarryEvidence !== true ||
      q.matrix.markerCount !== 12 || !exact(q.matrix.defaultEnabled, defaultLayerKeys) ||
      !Array.isArray(q.matrix.layers) || q.matrix.layers.length !== 12 ||
      !exact(q.matrix.layers.map(layer => layer?.key), layerKeys) ||
      !Array.isArray(q.matrix.specs) || q.matrix.specs.length !== 12 ||
      !exact(q.matrix.specs.map(spec => spec?.key), layerKeys) ||
      !q.matrix.layers.every(validMarkers)) return false
  const ids = q.matrix.layers.flatMap(layer => layer.markers.map(marker => marker.id))
  if (!stringsUnique(ids) || ids.filter(id => id.startsWith('cached-')).length !== 9 ||
      ids.filter(id => id.startsWith('fixture-')).length !== 3) return false
  if (!q.matrix.specs.every((spec, index) => isObject(spec) &&
      spec.key === q.matrix.layers[index].key &&
      spec.label === q.matrix.layers[index].label &&
      spec.group === q.matrix.layers[index].group &&
      spec.defaultEnabled === q.matrix.layers[index].defaultEnabled &&
      spec.supportsClickback === true)) return false
  if (q.matrix.layers.find(layer => layer.key === 'actual_fill')?.label !== '模型历史成交') return false
  const click = q.clickbackFixtures
  if (!keysExact(click, ['actualFill', 'riskRejection']) ||
      !isObject(click.actualFill) || click.actualFill.readOnly !== true ||
      !isObject(click.actualFill.layer) ||
      click.actualFill.layer.key !== 'actual_fill' || click.actualFill.layer.label !== '模型历史成交' ||
      !positive(click.actualFill.finalPnlUsdt) || !isObject(click.actualFill.factorSnapshot) ||
      !text(click.actualFill.factorSnapshot.tradeId) ||
      !strings(click.actualFill.evidenceRefs) || click.actualFill.evidenceRefs.length === 0 ||
      !isObject(click.actualFill.marketSnapshot) || !strings(click.actualFill.orderRefs) ||
      click.actualFill.marketSnapshot.exchangeFill !== false ||
      click.actualFill.marketSnapshot.fillClassification !== 'historical_model_fill' ||
      !isObject(click.riskRejection) || click.riskRejection.readOnly !== true ||
      !isObject(click.riskRejection.layer) || !isObject(click.riskRejection.marker) ||
      !isObject(click.riskRejection.factorSnapshot) ||
      !text(click.riskRejection.factorSnapshot.opportunityId) ||
      !strings(click.riskRejection.evidenceRefs) || click.riskRejection.evidenceRefs.length === 0 ||
      click.riskRejection.layer.key !== 'risk_rejection' || click.riskRejection.finalPnlUsdt !== null ||
      click.riskRejection.marker.id !== 'cached-risk-reject-btc') return false
  const fill = q.actualFillEvidenceBoundary
  if (!isObject(fill) || fill.classification !== 'historical_model_fill' ||
      fill.exchangeFill !== false ||
      fill.label !== '模型历史成交（非交易所成交回报）' ||
      !text(fill.source)) return false
  const derivation = q.supportResistanceDerivation
  if (!isObject(derivation) || derivation.usesPlanTriggerOrInvalidAsZone !== false ||
      !text(derivation.source) || !isObject(derivation.supportSource) ||
      !isObject(derivation.resistanceSource) ||
      !isObject(derivation.supportZone) || !isObject(derivation.resistanceZone)) return false
  const validZoneSource = (source, kind) => isObject(source) && source.kind === kind &&
    source.method === 'prior_6_4h_low_high_with_0.15_atr_band' &&
    source.atrWindow === 14 && positive(source.atr) && near(source.bandAtr, 0.15) &&
    positive(source.bandWidth) && count(source.barIndex) && count(source.priorStartIndex) &&
    count(source.priorEndIndex) && source.priorStartIndex < source.priorEndIndex &&
    source.priorEndIndex < source.barIndex && iso(source.barOpenUtc) &&
    positive(source.priorSupportLow) && positive(source.priorResistanceHigh) &&
    source.priorSupportLow <= source.priorResistanceHigh &&
    text(source.evidence)
  const validZone = (zone, center) => isObject(zone) && positive(zone.lower) &&
    near(zone.center, center) && zone.lower < zone.center && zone.center < zone.upper &&
    near(zone.upper - zone.lower, 2 * derivation.supportSource.bandWidth)
  if (!validZoneSource(derivation.supportSource, 'support') ||
      !validZoneSource(derivation.resistanceSource, 'resistance') ||
      !validZone(derivation.supportZone, derivation.supportSource.priorSupportLow) ||
      !validZone(derivation.resistanceZone, derivation.resistanceSource.priorResistanceHigh)) return false
  const toggles = q.toggleFixture
  if (!isObject(toggles) || !isObject(toggles.withoutToggles) || !isObject(toggles.custom) ||
      !isObject(toggles.custom.layers) ||
      toggles.withoutToggles.defaultOnly !== true ||
      !exact(toggles.withoutToggles.enabled, defaultLayerKeys) ||
      toggles.custom.defaultOnly !== false ||
      !exact(toggles.custom.enabled, [
        'resistance', 'trend', 'entry_long', 'actual_fill', 'take_profit', 'stop_loss', 'ai_analysis_time',
      ])) return false
  return Object.keys(toggles.custom.layers).length === 12 &&
    exact(Object.keys(toggles.custom.layers).sort(), [...layerKeys].sort())
}

function validQ52(q) {
  if (!isObject(q) || q.status !== 'offline_income_contract_complete_exchange_accounts_unverified' ||
      q.fixtureProvenance !== 'deterministic_offline_fixture' ||
      !exact(q.requiredMetrics, incomeMetricKeys) ||
      !keysExact(q.modes, incomeModesKeys) ||
      !strings(q.productionGaps) || q.productionGaps.length !== 4 ||
      !isObject(q.modes.backtest) || !isObject(q.modes.demo) ||
      !isObject(q.modes.live) || !isObject(q.modes.shadow) ||
      !isObject(q.modes.shadow.legacySnapshot) ||
      q.modes.backtest.available !== true || q.modes.backtest.netPnlUsdt !== null ||
      q.modes.demo.available !== false || q.modes.demo.netPnlUsdt !== null ||
      q.modes.live.available !== false || q.modes.live.netPnlUsdt !== null ||
      q.modes.shadow.available !== true || q.modes.shadow.currentV12ShadowAvailable !== false ||
      q.modes.shadow.legacySnapshot.notCurrentV12ShadowEvidence !== true ||
      q.modes.shadow.legacySnapshot.accountCount !== 7) return false
  const cached = q.cachedQ45Attribution
  if (!isObject(cached) || cached.notLiveAccountEvidence !== true ||
      cached.provenance !== 'cached_round4_deterministic_offline_simulator_fixture' ||
      !Array.isArray(cached.rows) || cached.rows.length !== 3 || !near(cached.totalNetUsdt, 40.2)) return false
  const cohortPolicy = q.cohortPolicy
  if (!keysExact(cohortPolicy, [
    'allowedEnvironments', 'fixtureAccountId', 'fixtureEnvironment',
    'rejectsMixedAccounts', 'rejectsMixedEnvironments',
    'requiresAccountId', 'requiresEnvironment',
  ]) || !exact(cohortPolicy.allowedEnvironments, ['backtest', 'shadow', 'demo', 'live']) ||
      !text(cohortPolicy.fixtureAccountId) || cohortPolicy.fixtureEnvironment !== 'demo' ||
      !['rejectsMixedAccounts', 'rejectsMixedEnvironments',
        'requiresAccountId', 'requiresEnvironment'].every(key => cohortPolicy[key] === true)) return false
  const fixture = q.fixture
  if (!isObject(fixture) || fixture.timezone !== 'Asia/Shanghai' || fixture.provenance !== 'deterministic_offline_fixture' ||
      !iso(fixture.asOfBeijing) || !iso(fixture.asOfUtc) || !iso(fixture.inceptionUtc) ||
      fixture.accountId !== cohortPolicy.fixtureAccountId ||
      fixture.environment !== cohortPolicy.fixtureEnvironment ||
      !isObject(fixture.cohort) || fixture.cohort.ok !== true ||
      !exact(fixture.cohort.accounts, [fixture.accountId]) ||
      !exact(fixture.cohort.environments, [fixture.environment]) ||
      !exact(fixture.cohort.blockers, []) ||
      !positive(fixture.principalUsdt) || !keysExact(fixture.periods, incomePeriodKeys) ||
      !Array.isArray(fixture.calendar) || fixture.calendar.length !== 5 ||
      !Array.isArray(fixture.trades) || fixture.trades.length !== 5 ||
      !Array.isArray(fixture.settlementCycles) || fixture.settlementCycles.length !== 5) return false
  if (!incomePeriodKeys.every(key => {
    const period = fixture.periods[key]
    return isObject(period) && text(period.label) && iso(period.fromUtc) && iso(period.toUtc) &&
      finite(period.netPnlUsdt) && finite(period.totalEquityUsdt) && count(period.tradeCount) &&
      finite(period.actualPrincipalReturnFraction) && finite(period.actualPrincipalReturnPct) &&
      boolean(period.complete) &&
      near(period.actualPrincipalReturnPct, period.actualPrincipalReturnFraction * 100) &&
      near(period.actualPrincipalReturnPct, period.netPnlUsdt / fixture.principalUsdt * 100)
  })) return false
  const attribution = fixture.attribution
  if (!isObject(attribution) || !isObject(attribution.byProduct) ||
      !exact(Object.keys(attribution.byProduct).sort(), ['BTC', 'QQQ', 'SPY', 'XAU']) ||
      !keysExact(attribution.bySide, ['long', 'short']) || !isObject(attribution.total) ||
      !near(attribution.attributionResidualUsdt, 0, 1e-12) ||
      attribution.total.tradeCount !== 5 || !near(attribution.total.netPnlUsdt, fixture.periods.cumulative.netPnlUsdt)) return false
  const productItems = Object.values(attribution.byProduct)
  if (![...productItems, ...Object.values(attribution.bySide)].every(item => isObject(item) &&
      finite(item.grossPnlUsdt) && finite(item.feesUsdt) && finite(item.fundingUsdt) &&
      finite(item.executionDeviationUsdt) && finite(item.netPnlUsdt) && count(item.tradeCount) &&
      near(item.netPnlUsdt, item.grossPnlUsdt - item.feesUsdt + item.fundingUsdt - item.executionDeviationUsdt))) return false
  if (!fixture.calendar.every(day => isObject(day) && text(day.beijingDate) &&
      iso(day.fromUtc) && iso(day.toUtc) && finite(day.netPnlUsdt) &&
      finite(day.totalEquityUsdt) && count(day.tradeCount) && Array.isArray(day.trades) &&
      day.trades.every(trade => isObject(trade) && text(trade.tradeId) &&
        text(trade.strategyId) && text(trade.strategyVersion) &&
        iso(trade.closedAtBeijing) && iso(trade.closedAtUtc) &&
        finite(trade.netPnlUsdt) && text(trade.reason) &&
        strings(trade.orderIds) && trade.orderIds.length > 0 &&
        iso(trade.settlementCycleStartUtc)) &&
      (day.tradeCount > 0 || strings(day.noTradeReason) && day.noTradeReason.length > 0))) return false
  const calendarNet = fixture.calendar.reduce((sum, day) => sum + day.netPnlUsdt, 0)
  const calendarTrades = fixture.calendar.reduce((sum, day) => sum + day.tradeCount, 0)
  if (!near(calendarNet, fixture.periods.cumulative.netPnlUsdt) || calendarTrades !== 5) return false
  if (!fixture.trades.every(trade => isObject(trade) && text(trade.tradeId) &&
      trade.accountId === fixture.accountId && trade.environment === fixture.environment &&
      text(trade.symbol) && ['long', 'short'].includes(trade.side) &&
      iso(trade.openedAtUtc) && iso(trade.openedAtBeijing) && iso(trade.closedAtUtc) &&
      iso(trade.closedAtBeijing) && finite(trade.grossPnlUsdt) && finite(trade.feesUsdt) &&
      finite(trade.fundingUsdt) && finite(trade.executionDeviationUsdt) &&
      finite(trade.netPnlUsdt) && strings(trade.orderIds) && trade.orderIds.length > 0 &&
      near(trade.netPnlUsdt, trade.grossPnlUsdt - trade.feesUsdt + trade.fundingUsdt - trade.executionDeviationUsdt) &&
      boolean(trade.abnormalFill))) return false
  const periodAttribution = fixture.periodAttribution
  if (!keysExact(periodAttribution, incomePeriodKeys)) return false
  for (const key of incomePeriodKeys) {
    const item = periodAttribution[key]
    const period = fixture.periods[key]
    if (!isObject(item) || !isObject(item.byProduct) || !isObject(item.bySide) ||
        !isObject(item.total) || !near(item.attributionResidualUsdt, 0, 1e-12) ||
        !keysExact(item.bySide, ['long', 'short']) ||
        !Object.keys(item.byProduct).every(symbol => ['BTC', 'QQQ', 'SPY', 'XAU'].includes(symbol)) ||
        !near(item.total.netPnlUsdt, period.netPnlUsdt) ||
        item.total.tradeCount !== period.tradeCount) return false
    const items = [...Object.values(item.byProduct), ...Object.values(item.bySide), item.total]
    if (!items.every(value => isObject(value) && finite(value.grossPnlUsdt) &&
        finite(value.feesUsdt) && finite(value.fundingUsdt) &&
        finite(value.executionDeviationUsdt) && finite(value.netPnlUsdt) &&
        count(value.tradeCount) &&
        near(value.netPnlUsdt,
          value.grossPnlUsdt - value.feesUsdt + value.fundingUsdt - value.executionDeviationUsdt))) return false
    const productNet = Object.values(item.byProduct).reduce((sum, value) => sum + value.netPnlUsdt, 0)
    const sideNet = Object.values(item.bySide).reduce((sum, value) => sum + value.netPnlUsdt, 0)
    if (!near(productNet, item.total.netPnlUsdt) || !near(sideNet, item.total.netPnlUsdt)) return false
  }
  const boundary = q.periodBoundaryFixture
  if (!fixture.settlementCycles.every(cycle => isObject(cycle) &&
      iso(cycle.settlementCycleStartUtc) && iso(cycle.settlementCycleEndUtc) &&
      finite(cycle.netPnlUsdt) && count(cycle.tradeCount) &&
      text(cycle.kind) && strings(cycle.utcDates) && cycle.utcDates.length > 0 &&
      strings(cycle.beijingDates) && cycle.beijingDates.length > 0)) return false
  const metrics = fixture.metrics
  if (!isObject(metrics) || !positive(metrics.highestSingleTradeMarginUsdt) ||
      !positive(metrics.maximumPortfolioRiskUsdt) ||
      metrics.highestMarginUsedUsdt < metrics.highestSingleTradeMarginUsdt ||
      !near(metrics.riskBudgetUtilizationPct,
        metrics.maximumPortfolioRiskUsdt / metrics.riskBudgetUsdt * 100) ||
      !near(metrics.endingEquityUsdt, fixture.principalUsdt + fixture.periods.cumulative.netPnlUsdt)) return false
  return isObject(boundary) && text(boundary.naturalDayRule) && text(boundary.settlementCycleRule) &&
    isObject(boundary.boundaryTrade) && text(boundary.boundaryTrade.tradeId) &&
    iso(boundary.boundaryTrade.closedAtUtc) && iso(boundary.boundaryTrade.closedAtBeijing) &&
    positive(metrics.endingEquityUsdt) && positive(metrics.highestMarginUsedUsdt) &&
    count(metrics.longestLosingStreak) && finite(metrics.maxDrawdownPct) &&
    finite(metrics.maxDrawdownUsdt) && finite(metrics.currentDrawdownPct) &&
    positive(metrics.riskBudgetUsdt) && finite(metrics.riskBudgetUtilizationPct) &&
    isObject(metrics.adverseLossStressFixture)
}

function forbiddenKeysPresent(value, forbidden, seen = new Set()) {
  if (value === null || typeof value !== 'object' || seen.has(value)) return false
  seen.add(value)
  if (Array.isArray(value)) return value.some(item => forbiddenKeysPresent(item, forbidden, seen))
  return Object.entries(value).some(([key, item]) =>
    forbidden.includes(key.toLowerCase().replace(/[^a-z]/g, '')) ||
    forbiddenKeysPresent(item, forbidden, seen))
}

function validAiStages(stages, fixture = false) {
  if (!Array.isArray(stages) || stages.length !== 7 || !exact(stages.map(stage => stage?.stage), aiStages)) return false
  let previousCompleted = -Infinity
  return stages.every(stage => {
    const valid = isObject(stage) && text(stage.evidenceRef) && text(stage.summary) &&
    (fixture ? (stage.status === 'completed' && text(stage.label) &&
      iso(stage.startedAt) && iso(stage.completedAt) && hash(stage.inputDigest) &&
      hash(stage.outputDigest) && Date.parse(stage.startedAt) <= Date.parse(stage.completedAt) &&
      Date.parse(stage.startedAt) >= previousCompleted) : stage.evidenceAvailable === true)
    if (fixture && valid) previousCompleted = Date.parse(stage.completedAt)
    return valid
  })
}

function validQ53(q) {
  const state = q?.actualAiState
  if (!isObject(q) || q.status !== 'offline_task_evidence_complete_live_ai_research_absent' ||
      q.internalReasoningExposed !== false || q.taskDigestReproducible !== true ||
      !exact(q.requiredStages, aiStages) ||
      !isObject(state) || state.advisoryOnly !== true || state.advisoryCannotMutateDecision !== true ||
      state.calls !== 0 || state.estimatedCostUsd !== 0 || state.executionEvidence !== false ||
      state.payingDailyBudgetUsd !== 0 || state.proposalPipelineAvailable !== false ||
      state.proposalPipelineContractPresent !== true || state.providerConfigured !== false ||
      state.serverCostKnown !== false || state.serverCostUsd !== null ||
      !Array.isArray(q.actualAiTasks) || q.actualAiTasks.length !== 0 ||
      !strings(q.productionGaps) || q.productionGaps.length !== 3) return false
  const cached = q.cachedDeterministicResearchTask
  if (!isObject(cached) || cached.aiUsed !== false || cached.apiCalls !== 0 ||
      cached.internalReasoningExposed !== false || cached.progressClaimed !== false ||
      cached.executionTimestampsKnown !== false || cached.status !== 'evidence_verified_not_live_progress' ||
      !validAiStages(cached.stages, false) || !isObject(cached.resources) ||
      cached.resources.resourceAccountingKnown !== false ||
      cached.resources.cpuSeconds !== null || cached.resources.computeUnits !== null ||
      cached.resources.memoryMegabyteSeconds !== null ||
      !Array.isArray(cached.findings) || cached.findings.length !== 2 ||
      !cached.findings.every(item => isObject(item) && text(item.text) && text(item.evidenceRef)) ||
      !Array.isArray(cached.eliminated) || cached.eliminated.length !== 1 ||
      !cached.eliminated.every(item => isObject(item) && text(item.kind) &&
        count(item.count) && strings(item.reasons) && item.reasons.length > 0) ||
      !Array.isArray(cached.conclusions) || cached.conclusions.length !== 1 ||
      !cached.conclusions.every(item => isObject(item) && boolean(item.formalPromotion) &&
        text(item.text))) return false
  const fixture = q.taskLedgerFixture
  if (!isObject(fixture) || fixture.mode !== 'deterministic_offline_fixture' ||
      fixture.completedStageCount !== 7 || fixture.progressFraction !== 1 ||
      fixture.internalReasoningExposed !== false || !hash(fixture.taskDigest) ||
      !validAiStages(fixture.stages, true) || !isObject(fixture.resources) ||
      !finite(fixture.resources.computeUnits) || !finite(fixture.resources.cpuSeconds) ||
      !finite(fixture.resources.memoryMegabyteSeconds) ||
      !strings(fixture.findings) || fixture.findings.length === 0 ||
      !Array.isArray(fixture.candidates) || fixture.candidates.length === 0 ||
      !fixture.candidates.every(item => isObject(item) && text(item.id) && text(item.status)) ||
      !Array.isArray(fixture.eliminated) || fixture.eliminated.length === 0 ||
      !fixture.eliminated.every(item => isObject(item) && text(item.id) && text(item.reason)) ||
      !Array.isArray(fixture.conclusions) || fixture.conclusions.length === 0 ||
      !fixture.conclusions.every(item => isObject(item) && text(item.text))) return false
  const policy = q.usageAndResourcePolicy
  if (!isObject(policy) || !strings(policy.forbiddenInternalReasoningFields) ||
      policy.hardDailyCapRequiredBeforePaidCall !== true || policy.reportApiCalls !== true ||
      policy.reportComputeResources !== true || policy.reportEstimatedCost !== true ||
      policy.selfReportedProgressMustMatchEvidence !== true ||
      policy.unknownResourceFieldsRemainNull !== true) return false
  const rejection = q.validationRejections?.plannedWithFailedStage
  const chronology = q.fixtureChronology
  const reportAsOf = Date.parse(chronology?.reportAsOfUtc)
  const chronological = isObject(chronology) &&
    keysExact(chronology, [
      'allStageTimestampsWithinReportAsOf', 'monotonicChronology', 'reportAsOfUtc', 'stages',
    ]) && iso(chronology.reportAsOfUtc) &&
    chronology.allStageTimestampsWithinReportAsOf === true &&
    chronology.monotonicChronology === true &&
    Array.isArray(chronology.stages) && chronology.stages.length === 7 &&
    exact(chronology.stages.map(stage => stage?.stage), aiStages) &&
    chronology.stages.every((stage, index) => isObject(stage) && iso(stage.startedAt) &&
      iso(stage.completedAt) && Date.parse(stage.startedAt) <= Date.parse(stage.completedAt) &&
      Date.parse(stage.completedAt) <= reportAsOf &&
      (index === 0 || Date.parse(stage.startedAt) >= Date.parse(chronology.stages[index - 1].completedAt)) &&
      stage.startedAt === fixture.stages[index].startedAt &&
      stage.completedAt === fixture.stages[index].completedAt)
  return keysExact(q.validationRejections, ['plannedWithFailedStage']) && chronological &&
    isObject(rejection) && rejection.rejected === true &&
    rejection.error === 'planned task must keep every stage pending' &&
    rejection.provenance === 'dynamic_validation_of_deterministic_offline_fixture' &&
    isObject(rejection.input) && rejection.input.status === 'planned' &&
    Array.isArray(rejection.input.stages) && rejection.input.stages.length === 7 &&
    exact(rejection.input.stages.map(stage => stage?.stage), aiStages) &&
    rejection.input.stages[0].status === 'failed' &&
    rejection.input.stages.slice(1).every(stage => stage.status === 'pending') &&
    iso(rejection.input.stages[0].startedAt) &&
    Date.parse(rejection.input.stages[0].startedAt) <= reportAsOf &&
    !forbiddenKeysPresent(q, policy.forbiddenInternalReasoningFields)
}

function validScheduleWindow(window) {
  return isObject(window) && window.complete === true && window.onSchedule === true &&
    window.timezone === 'Asia/Shanghai' && ['daily', 'weekly'].includes(window.kind) &&
    text(window.label) && iso(window.startUtc) && iso(window.endUtc) &&
    iso(window.startBeijing) && iso(window.endBeijing) &&
    iso(window.scheduledRunBeijing) && positive(window.startMillis) && positive(window.endMillis) &&
    window.endMillis > window.startMillis &&
    Date.parse(window.startUtc) === window.startMillis && Date.parse(window.endUtc) === window.endMillis
}

function validOperatingReport(report, type) {
  if (!isObject(report) || report.reportType !== type || !hash(report.reportId) ||
      report.provenance !== 'deterministic_offline_report_fixture' ||
      report.scheduled !== true || report.complete !== true || report.coverageComplete !== true ||
      !hash(report.programStatsDigest) ||
      !validScheduleWindow(report.window) || report.window.kind !== type ||
      !finite(report.netPnlUsdt) || !finite(report.capitalChangeUsdt) ||
      !finite(report.feesUsdt) || !nonnegative(report.feesUsdt) ||
      !finite(report.fundingUsdt) || !finite(report.executionDeviationUsdt) ||
      report.accountReconciled !== true || !near(report.accountReconciliationResidualUsdt, 0, 1e-10) ||
      !count(report.tradeCount) || !boolean(report.expectationCoverageKnown) ||
      !nullableNumber(report.expectationDeviationUsdt) ||
      !isObject(report.aiSupplement) || report.aiSupplement.used !== false ||
      report.aiSupplement.provider !== null || report.aiSupplement.estimatedCostUsd !== 0 ||
      !Array.isArray(report.abnormalFills) || !Array.isArray(report.protectionTriggers) ||
      !Array.isArray(report.newFactors) || !Array.isArray(report.failedExperiments) ||
      !Array.isArray(report.followUpTasks) || !Array.isArray(report.strategyHealth) ||
      !report.abnormalFills.every(item => isObject(item) && text(item.tradeId) && text(item.reason)) ||
      !report.protectionTriggers.every(item => isObject(item) && text(item.level) && text(item.reason)) ||
      !report.newFactors.every(item => isObject(item) && text(item.id) && text(item.status)) ||
      !report.failedExperiments.every(item => isObject(item) && text(item.id) && text(item.reason)) ||
      !report.followUpTasks.every(item => isObject(item) && text(item.taskId) && text(item.status)) ||
      !report.strategyHealth.every(item => isObject(item) && text(item.strategyId) && text(item.status))) return false
  const accountContext = text(report.accountId) &&
    ['backtest', 'shadow', 'demo', 'live'].includes(report.environment) &&
    isObject(report.tradeCohort) && report.tradeCohort.ok === true &&
    exact(report.tradeCohort.accounts, [report.accountId]) &&
    exact(report.tradeCohort.environments, [report.environment]) &&
    exact(report.tradeCohort.blockers, [])
  const emptyContext = report.accountId === null && report.environment === null &&
    report.tradeCohort === null
  if (!accountContext && !(report.tradeCount === 0 && emptyContext)) return false
  if (report.tradeCount === 0) {
    return report.bestTrade === null && report.worstTrade === null &&
      report.noTradeReasonKnown === true && text(report.noTradeReason)
  }
  return isObject(report.bestTrade) && isObject(report.worstTrade) &&
    finite(report.bestTrade.netPnlUsdt) && finite(report.worstTrade.netPnlUsdt) &&
    text(report.bestTrade.tradeId) && text(report.worstTrade.tradeId)
}

function validQ54(q) {
  if (!isObject(q) || q.status !== 'offline_operating_report_policy_verified_scheduler_not_started' ||
      q.schedulerStarted !== false || q.externalProviderCalled !== false ||
      q.aiSupplementUsed !== false || !allTrue(q.requiredContentCoverage) ||
      !keysExact(q.requiredContentCoverage, reportCoverageKeys) ||
      !strings(q.productionGaps) || q.productionGaps.length !== 3 ||
      !validOperatingReport(q.dailyReportFixture, 'daily') ||
      !validOperatingReport(q.weeklyReportFixture, 'weekly') ||
      !validOperatingReport(q.noTradeReportFixture, 'daily') ||
      !validOperatingReport(q.weeklyProfitabilityCompleteFixture, 'weekly') ||
      q.noTradeReportFixture.tradeCount !== 0 ||
      !isObject(q.monthlyReviewBoundary) || q.monthlyReviewBoundary.isOperatingReport !== false ||
      q.monthlyReviewBoundary.roundFourPromotionApproved !== false ||
      !isObject(q.cachedExistingScheduler) || q.cachedExistingScheduler.daemonRunning !== false ||
      !Array.isArray(q.cachedExistingScheduler.dailyAndWeeklyJobs) ||
      q.cachedExistingScheduler.dailyAndWeeklyJobs.length !== 2 ||
      !text(q.cachedExistingScheduler.gap)) return false
  const policy = q.schedulePolicy
  if (!isObject(policy) || policy.timezone !== 'Asia/Shanghai' ||
      policy.daily?.hour !== 8 || policy.daily?.minute !== 0 ||
      policy.daily?.target !== 'previous_complete_beijing_natural_day' ||
      policy.weekly?.hour !== 8 || policy.weekly?.minute !== 0 ||
      policy.weekly?.weekday !== 'Monday' ||
      policy.weekly?.target !== 'previous_complete_beijing_week_inclusive_UTC_cross_midnight_rule' ||
      !validScheduleWindow(policy.weeklyRunFixture?.window) ||
      policy.weeklyRunFixture.runAt !== policy.weeklyRunFixture.window.scheduledRunBeijing ||
      policy.nextDailyAfterReportAsOf?.runAtBeijing !== '2026-12-18T08:00:00+08:00' ||
      policy.nextWeeklyAfterReportAsOf?.runAtBeijing !== '2026-12-21T08:00:00+08:00') return false
  const review = q.weeklyReportFixture.profitabilityReview
  if (!isObject(review) || review.profitabilityClaimed !== false ||
      review.reviewComplete !== false || review.allComponentsAvailable !== false ||
      !exact(review.missingComponents, [
        'drawdown', 'fullCosts', 'capitalOpportunity', 'outOfSample', 'concentration',
      ]) || !keysExact(review.components, [
        'capitalOpportunity', 'concentration', 'drawdown', 'fullCosts', 'outOfSample',
      ]) || !Object.values(review.components).every(value => value === false) ||
      !isObject(review.drawdown) || review.drawdown.available !== false ||
      review.drawdown.status !== 'missing' || review.drawdown.evidenceRef !== null ||
      review.drawdown.maxDrawdownUsdt !== null || review.drawdown.maxDrawdownPct !== null ||
      !exact(review.drawdown.missingFields, ['maxDrawdownUsdt', 'maxDrawdownPct', 'evidenceRef']) ||
      !isObject(review.outOfSample) || review.outOfSample.available !== false ||
      review.outOfSample.independent !== false || review.outOfSample.status !== 'missing' ||
      review.outOfSample.evidenceRef !== null || review.outOfSample.netPnlUsdt !== null ||
      !exact(review.outOfSample.missingFields, [
        'available', 'independent', 'netPnlUsdt', 'capitalUsdt', 'elapsedDays', 'evidenceRef',
      ]) ||
      !isObject(review.capitalOpportunity) || review.capitalOpportunity.available !== false ||
      review.capitalOpportunity.status !== 'missing' || review.capitalOpportunity.evidenceRef !== null ||
      review.capitalOpportunity.annualRate !== null || review.capitalOpportunity.costUsdt !== null ||
      !exact(review.capitalOpportunity.missingFields, ['annualRate', 'costUsdt', 'evidenceRef']) ||
      !isObject(review.concentration) || review.concentration.available !== false ||
      review.concentration.status !== 'missing' || review.concentration.evidenceRef !== null ||
      review.concentration.maxProductRiskFraction !== null || review.concentration.maxTradePnlShare !== null ||
      !exact(review.concentration.missingFields, [
        'maxProductRiskFraction', 'maxTradePnlShare', 'evidenceRef',
      ]) ||
      !isObject(review.fullCosts) || review.fullCosts.complete !== false ||
      review.fullCosts.capitalOpportunityUsdt !== null || review.fullCosts.operatingCostUsd !== null ||
      review.fullCosts.netTotalCostUsdt !== null ||
      !exact(review.fullCosts.missingFields, ['capitalOpportunityUsdt', 'operatingCostUsd']) ||
      review.fullCosts.formula !==
        'fees - netFunding + executionDeviation + capitalOpportunity + operatingCost') return false
  const coveragePolicy = q.coveragePolicy
  const reviewPolicy = q.profitabilityReviewPolicy
  const probe = reviewPolicy?.invalidProbe
  const boundProbe = reviewPolicy?.outOfSampleBoundProbe
  const complete = q.weeklyProfitabilityCompleteFixture.profitabilityReview
  if (!keysExact(coveragePolicy, ['duplicateTradeIdsRejected', 'requiresExplicitCoverageComplete']) ||
      !allTrue(coveragePolicy) || !keysExact(reviewPolicy, [
        'invalidInputMakesReviewIncomplete', 'invalidProbe',
        'outOfSampleAbsurdPnlInvalidatesReview', 'outOfSampleBoundProbe',
        'outOfSamplePlausibilityFormula', 'reportsNetAfterFullCosts',
        'requiresAnnualRateInUnitInterval', 'requiresCapitalCostWithinRateDerivedCeiling',
        'requiresConcentrationInUnitInterval', 'requiresCostsWithinCapitalAndPnlBound',
        'requiresDerivedDrawdownConsistency', 'requiresDrawdownPctInPercentRange',
        'requiresOutOfSamplePeriodAndCapitalBounds',
      ]) || ![
        'invalidInputMakesReviewIncomplete', 'outOfSampleAbsurdPnlInvalidatesReview',
        'reportsNetAfterFullCosts', 'requiresAnnualRateInUnitInterval',
        'requiresCapitalCostWithinRateDerivedCeiling', 'requiresConcentrationInUnitInterval',
        'requiresCostsWithinCapitalAndPnlBound', 'requiresDerivedDrawdownConsistency',
        'requiresDrawdownPctInPercentRange', 'requiresOutOfSamplePeriodAndCapitalBounds',
      ].every(key => reviewPolicy[key] === true) ||
      reviewPolicy.outOfSamplePlausibilityFormula !==
        'abs(netPnlUsdt) <= capitalUsdt * 10 * elapsedDays / 365' ||
      !isObject(probe) || !isObject(probe.components) || probe.reviewComplete !== false ||
      probe.allComponentsAvailable !== false || probe.profitabilityClaimed !== false ||
      !exact(probe.missingComponents, ['fullCosts', 'capitalOpportunity', 'concentration']) ||
      probe.components.drawdown !== true || probe.components.outOfSample !== true ||
      probe.components.fullCosts !== false || probe.components.capitalOpportunity !== false ||
      probe.components.concentration !== false ||
      !Array.isArray(probe.validationErrors) || probe.validationErrors.length !== 3 ||
      !isObject(probe.capitalOpportunity) || !isObject(probe.concentration) ||
      !isObject(probe.fullCosts) ||
      probe.capitalOpportunity.status !== 'invalid' || probe.capitalOpportunity.available !== false ||
      probe.concentration.status !== 'invalid' || probe.concentration.available !== false ||
      probe.fullCosts.complete !== false || !isObject(probe.outOfSample) ||
      probe.outOfSample.available !== true || probe.outOfSample.independent !== true ||
      probe.outOfSample.withinPlausibilityBounds !== true ||
      !isObject(boundProbe) || boundProbe.available !== false ||
      boundProbe.status !== 'invalid' || boundProbe.netPnlUsdt !== 1e12 ||
      boundProbe.reason !== 'independent_oos_plausibility_or_bounds_invalid' ||
      boundProbe.withinPlausibilityBounds !== false ||
      !exact(boundProbe.invalidFields, ['netPnlUsdt']) ||
      !Array.isArray(boundProbe.validationErrors) || boundProbe.validationErrors.length !== 1 ||
      boundProbe.capitalUsdt !== 200 || boundProbe.elapsedDays !== 7 ||
      !near(boundProbe.maxAbsNetPnlUsdt, 200 * 10 * 7 / 365) ||
      !isObject(complete) || complete.reviewComplete !== true ||
      complete.allComponentsAvailable !== true || complete.profitabilityClaimed !== false ||
      !exact(complete.missingComponents, []) || !allTrue(complete.components) ||
      !exact(complete.validationErrors, []) ||
      !isObject(complete.capitalOpportunity) || !isObject(complete.concentration) ||
      !isObject(complete.drawdown) || !isObject(complete.outOfSample) ||
      !isObject(complete.fullCosts) ||
      !complete.capitalOpportunity.available ||
      complete.capitalOpportunity.status !== 'available' ||
      !complete.concentration.available ||
      complete.concentration.status !== 'available' ||
      !complete.drawdown.available || complete.drawdown.status !== 'available' ||
      !complete.outOfSample.available || complete.outOfSample.independent !== true ||
      complete.outOfSample.status !== 'available' ||
      complete.outOfSample.capitalUsdt !== 200 || complete.outOfSample.elapsedDays !== 7 ||
      complete.outOfSample.withinPlausibilityBounds !== true ||
      !near(complete.outOfSample.maxAbsNetPnlUsdt, 200 * 10 * 7 / 365) ||
      Math.abs(complete.outOfSample.netPnlUsdt) > complete.outOfSample.maxAbsNetPnlUsdt ||
      !complete.fullCosts.complete ||
      !near(complete.fullCosts.netTotalCostUsdt,
        complete.fullCosts.feesUsdt - complete.fullCosts.fundingNetUsdt +
        complete.fullCosts.executionDeviationUsdt + complete.fullCosts.capitalOpportunityUsdt +
        complete.fullCosts.operatingCostUsd) ||
      !near(complete.fullCosts.netAfterFullCostsUsdt,
        complete.grossPnlUsdt - complete.fullCosts.netTotalCostUsdt) ||
      !near(complete.drawdown.expectedPctAtBaseEquity,
        complete.drawdown.maxDrawdownUsdt / complete.drawdown.equityBaseUsdt * 100) ||
      complete.concentration.maxProductRiskFraction < 0 || complete.concentration.maxProductRiskFraction > 1 ||
      complete.concentration.maxTradePnlShare < 0 || complete.concentration.maxTradePnlShare > 1) return false
  return sameJson(q.dailyWindow, q.dailyReportFixture.window) &&
    sameJson(q.weeklyReportFixture.window, policy.weeklyRunFixture.window) &&
    q.dailyReportFixture.window.kind === 'daily' &&
    q.dailyReportFixture.window.scheduledRunBeijing === '2026-12-17T08:00:00+08:00' &&
    review.netPnlUsdt === q.weeklyReportFixture.netPnlUsdt &&
    review.expectationDeviationUsdt === q.weeklyReportFixture.expectationDeviationUsdt
}

function validSeverityHistory(history, initialSeverity, finalSeverity, escalated) {
  if (!Array.isArray(history) || history.length === 0 || !isObject(history[0])) return false
  const entries = Array.from(history)
  if (!entries.every((item, index) => isObject(item) && iso(item.at) &&
      boolean(item.escalated) && ['emergency', 'important', 'normal'].includes(item.to) &&
      (index === 0 ? item.from === null && item.escalated === false
        : text(item.from) && item.from === entries[index - 1].to &&
          item.escalated === (item.to !== entries[index - 1].to)))) return false
  const last = entries.at(-1)
  return entries[0].to === initialSeverity && last.to === finalSeverity &&
    last.escalated === escalated &&
    (escalated ? entries.some(item => item.escalated) && finalSeverity !== initialSeverity
      : finalSeverity === initialSeverity && entries.every(item => !item.escalated))
}

function validNotification(record, records) {
  if (!isObject(record) || !text(record.kind)) return false
  const baseKind = record.kind.replace(/:recovery$/, '')
  if (!text(record.id) || !text(record.dedupeKey) ||
      !hash(record.incidentToken) ||
      !severityMap[baseKind] || !['incident', 'recovery'].includes(record.notificationType) ||
      !['open', 'resolved'].includes(record.status) || !text(record.environment) ||
      !text(record.scope) || !text(record.summary) || !iso(record.firstSeenAt) ||
      !iso(record.lastSeenAt) || Date.parse(record.firstSeenAt) > Date.parse(record.lastSeenAt) ||
      !(record.resolvedAt === null || iso(record.resolvedAt)) ||
      !positiveCount(record.occurrenceCount) || !isObject(record.details) ||
      !strings(record.deliveredChannels) || record.deliveredChannels.length === 0 ||
      !record.deliveredChannels.every(channel => channel === 'inApp') ||
      !strings(record.blockedExternalChannels) || !boolean(record.externalAuthorizationRequired)) return false
  if (record.notificationType === 'recovery') {
    const incident = records.find(item => item?.id === record.recoveryOf)
    return text(record.recoveryOf) && isObject(incident) &&
      record.severity === incident.severity &&
      record.status === 'resolved'
  }
  return record.recoveryOf === null &&
    boolean(record.escalated) &&
    validSeverityHistory(record.severityHistory, severityMap[baseKind],
      record.severity, record.escalated)
}

function validQ55(q) {
  const snapshot = q?.snapshot
  if (!isObject(q) || q.status !== 'offline_notification_policy_verified_in_app_only' ||
      q.externalChannelsAuthorizationRequired !== true || text(q.productionGap) === false ||
      !isObject(q.defaultChannels) || q.defaultChannels.inApp !== true ||
      q.defaultChannels.email !== false || q.defaultChannels.wecom !== false ||
      q.defaultChannels.dingTalk !== false ||
      !keysExact(q.severityMap, Object.keys(severityMap)) ||
      Object.entries(severityMap).every(([key, value]) => q.severityMap[key] === value) === false ||
      !isObject(q.severityRequirements) ||
      !Object.entries(severityRequirements).every(([key, value]) => sameSet(q.severityRequirements[key], value)) ||
      !isObject(snapshot) || !keysExact(snapshot.channels, ['dingTalk', 'email', 'inApp', 'wecom']) ||
      snapshot.channels.inApp !== true || snapshot.channels.email !== false ||
      snapshot.channels.wecom !== false || snapshot.channels.dingTalk !== false ||
      snapshot.externalAuthorizationRequired !== true || snapshot.externalAuthorized !== false ||
      !Array.isArray(snapshot.records) || snapshot.records.length !== 13 ||
      snapshot.recordCount !== 13 || snapshot.openIncidentCount !== 11 ||
      !snapshot.records.every(record => validNotification(record, snapshot.records)) ||
      stringsUnique(snapshot.records.map(record => record.id)) === false) return false
  const bySeverity = { emergency: 0, important: 0, normal: 0 }
  snapshot.records.forEach(record => { bySeverity[record.severity] += 1 })
  if (!keysExact(snapshot.countsBySeverity, ['emergency', 'important', 'normal']) ||
      !Object.keys(bySeverity).every(key => snapshot.countsBySeverity[key] === bySeverity[key]) ||
      snapshot.records.filter(record => record.status === 'open').length !== 11) return false
  const dedupe = q.dedupeFixture
  const escalation = q.escalationFixture
  const outOfOrder = q.outOfOrderTimestampFixture
  const sameTimestamp = q.sameTimestampConflictFixture
  const recovery = q.recoveryFixture
  const redaction = q.redactionFixture
  const external = q.externalChannelFixture
  const observed = q.cachedProductionObservation
  return isObject(dedupe) && dedupe.duplicateDeduplicated === true &&
    dedupe.duplicateEscalated === true && dedupe.firstCreated === true &&
    dedupe.occurrenceCount === 2 &&
    dedupe.recordCountForIncident === 1 &&
    isObject(escalation) && escalation.fromSeverity === 'important' &&
    escalation.toSeverity === 'emergency' &&
    escalation.summaryUpdated === true &&
    exact(escalation.blockedExternalChannelsUpdated, ['email']) &&
    exact(escalation.deliveredChannelsUpdated, ['inApp']) &&
    sameJson(escalation.severityHistory, snapshot.records[0].severityHistory) &&
    isObject(outOfOrder) && outOfOrder.firstSeenAt === '2026-12-17T00:02:00Z' &&
    outOfOrder.lastSeenAt === '2026-12-17T00:20:00Z' &&
    outOfOrder.lastSeenMonotonic === true && outOfOrder.newerContentPreserved === true &&
    outOfOrder.occurrenceCount === 4 && outOfOrder.severity === 'emergency' &&
    outOfOrder.summary === 'latest observation 00:20' &&
    isObject(outOfOrder.details) && outOfOrder.details.marker === '00:20' &&
    isObject(sameTimestamp) && sameTimestamp.arrivalOrderBreaksTie === true &&
    sameTimestamp.olderContentIgnored === true &&
    sameTimestamp.deterministicReplayMatch === true &&
    exact(sameTimestamp.contentHistoryVersions, [1, 2]) &&
    validNotification(sameTimestamp.record, [sameTimestamp.record]) &&
    sameTimestamp.record.contentVersion === 2 &&
    sameTimestamp.record.contentUpdatedBySequence === 2 &&
    sameTimestamp.record.contentUpdateReason === 'same_timestamp_arrival_order' &&
    sameTimestamp.record.contentUpdatedAt === '2026-12-17T00:10:00Z' &&
    sameTimestamp.record.ignoredOlderContentCount === 1 &&
    sameTimestamp.record.summary === 'content version B' &&
    sameTimestamp.record.details.version === 'B' &&
    Array.isArray(sameTimestamp.record.contentHistory) &&
    sameTimestamp.record.contentHistory.length === 2 &&
    exact(sameTimestamp.record.contentHistory.map(item => item?.version), [1, 2]) &&
    sameTimestamp.record.contentHistory.every(item => isObject(item) &&
      item.occurredAt === '2026-12-17T00:10:00Z') &&
    sameTimestamp.record.contentHistory[1].arrivalSequence === 2 &&
    sameTimestamp.record.contentHistory[1].updateReason === 'same_timestamp_arrival_order' &&
    isObject(recovery) && recovery.baseStatus === 'resolved' &&
    recovery.recoveryCreated === true && text(recovery.recoveryOf) &&
    snapshot.records.some(record => record.id === recovery.recoveryOf) &&
    recovery.repeatedRecoveryIdempotent === true &&
    isObject(redaction) && strings(redaction.leakedFields) && redaction.leakedFields.length === 0 &&
    redaction.sensitiveValuesExcluded === true && isObject(redaction.detailsRedacted) &&
    ['accountId', 'apiKey', 'email', 'phone', 'username'].every(key => redaction.detailsRedacted[key] === '[redacted]') &&
    isObject(external) && exact(external.delivered, ['inApp']) && exact(external.blocked, ['email']) &&
    exact(external.requested, ['inApp', 'email']) &&
    isObject(observed) && observed.dedupePresent === false &&
    observed.deliveryTracePresent === false && observed.inboxPresent === false
}

function validRiskPreview(preview, matrixAction) {
  if (!isObject(preview) || preview.action !== matrixAction.action ||
      preview.title !== matrixAction.title || preview.allowed !== true ||
      preview.executed !== false || preview.networkCalled !== false ||
      preview.environment !== 'demo' || preview.exchangeFinalStatus !== 'NOT_SUBMITTED' ||
      preview.provenance !== 'offline_preview_only' || !hash(preview.previewId) ||
      preview.idempotencyKey !== `risk:${preview.previewId}` ||
      !hash(preview.stateDigest) || preview.direction !== matrixAction.direction ||
      preview.pauseNewEntries !== matrixAction.pausesNewEntries ||
      preview.researchPaused !== matrixAction.pausesResearch ||
      preview.reduceOnlyCloseOrders !== matrixAction.reduceOnly ||
      preview.emergencyLatch !== matrixAction.emergency ||
      !boolean(preview.manageExistingAllowed) || !boolean(preview.cancellationOnly) ||
      !boolean(preview.realMoneyConfirmationRequired) || !boolean(preview.confirmationRequired) ||
      preview.newEntriesPausedBefore !== false ||
      !strings(preview.manualOrdersExcluded) || !exact(preview.manualOrdersExcluded, ['demo-order-manual-open']) ||
      !strings(preview.manualPositionsExcluded) || !exact(preview.manualPositionsExcluded, ['demo-manual-spy-long']) ||
      !Array.isArray(preview.ordersToCancel) || !Array.isArray(preview.positionsToClose) ||
      !Array.isArray(preview.plannedCommands) || !Array.isArray(preview.strategiesToStop) ||
      !strings(preview.affectedStrategyIds) ||
      (matrixAction.stopsStrategies
        ? !exact(preview.affectedStrategyIds, preview.strategiesToStop)
        : preview.strategiesToStop.length !== 0) ||
      !Array.isArray(preview.blockers) || preview.blockers.length !== 0 ||
      !Array.isArray(preview.excludedStrategyIds) || preview.excludedStrategyIds.length !== 0 ||
      !Array.isArray(preview.unknownOrderStatuses) || preview.unknownOrderStatuses.length !== 0 ||
      !isObject(preview.scope) || preview.scope.environment !== 'demo' ||
      !exact(preview.scope.excludedStrategyIds, preview.excludedStrategyIds) ||
      preview.scope.allStrategies !== (matrixAction.action === 'close_all_strategies') ||
      (matrixAction.requiresProduct ? !text(preview.scope.product) : preview.scope.product !== null)) return false
  const snapshotAge = Date.parse(preview.snapshotExpiresAt) - Date.parse(preview.snapshotCapturedAt)
  if (!iso(preview.snapshotCapturedAt) || !iso(preview.snapshotExpiresAt) ||
      !iso(preview.reconciliationCompletedAt) || preview.snapshotMaxAgeSeconds !== 30 ||
      preview.reconciliationMaxAgeSeconds !== 60 || snapshotAge !== 30000 ||
      !text(preview.snapshotId) || !text(preview.reconciliationId) ||
      new Set(preview.ordersToCancel.map(order => order?.orderId)).size !== preview.ordersToCancel.length ||
      new Set(preview.positionsToClose.map(position => position?.positionId)).size !== preview.positionsToClose.length) return false
  const backendStatuses = ['NOTTRADED', 'PARTTRADED', 'SUBMITTING']
  if (!preview.ordersToCancel.every(order => isObject(order) &&
      backendStatuses.includes(order.status) && order.environment === 'demo' &&
      order.ownerType === 'strategy' && text(order.strategyId) &&
      ['open', 'increase'].includes(order.purpose) && positive(order.quantity) &&
      nonnegative(order.filledQuantity) && order.filledQuantity <= order.quantity) ||
      !preview.positionsToClose.every(position => isObject(position) &&
        position.environment === 'demo' && position.ownerType === 'strategy' &&
        text(position.strategyId) && positive(position.contracts) && positive(position.averagePrice))) return false
  const expectedNewRisk = !['pause_open', 'close_all_strategies', 'emergency_protect'].includes(matrixAction.action)
  if (preview.newRiskAllowedAfter !== expectedNewRisk) return false
  const kinds = preview.plannedCommands.map(command => command?.kind)
  if (!preview.plannedCommands.every(command => isObject(command) &&
      ['stop_strategy', 'cancel_order', 'close_position', 'pause_new_entries', 'pause_research'].includes(command.kind))) return false
  const cancelCommands = preview.plannedCommands.filter(command => command.kind === 'cancel_order')
  if (cancelCommands.length !== preview.ordersToCancel.length ||
      !sameSet(cancelCommands.map(command => command.orderId),
        preview.ordersToCancel.map(order => order.orderId)) ||
      !cancelCommands.every(command => {
        const order = preview.ordersToCancel.find(item => item.orderId === command.orderId)
        return isObject(order) && positive(command.quantity) &&
          near(command.quantity, order.quantity) &&
          nonnegative(command.previewFilledQuantity) &&
          near(command.previewFilledQuantity, order.filledQuantity) &&
          positive(command.remainingQuantity) &&
          near(command.remainingQuantity, command.quantity - command.previewFilledQuantity) &&
          command.previewFilledQuantity < command.quantity &&
          command.reduceOnly === false && text(command.symbol) &&
          ['long', 'short'].includes(command.side)
      })) return false
  if (matrixAction.action === 'close_all_strategies') {
    const stopCount = preview.strategiesToStop.length
    if (stopCount === 0 || !exact(kinds, [
      ...Array(stopCount).fill('stop_strategy'),
      ...Array(preview.ordersToCancel.length).fill('cancel_order'),
      ...Array(preview.positionsToClose.length).fill('close_position'),
    ])) return false
    if (!sameSet(preview.plannedCommands.slice(0, stopCount).map(command => command.strategyId),
      preview.strategiesToStop)) return false
  }
  if (matrixAction.closesPositions &&
      !preview.plannedCommands.filter(command => command.kind === 'close_position')
        .every(command => command.reduceOnly === true && text(command.strategyId))) return false
  return true
}

function validQ56(q) {
  const matrix = q?.actionMatrix
  const topKeys = [
    'accountIsolationFixture', 'actionMatrix', 'allCloseOrdersReduceOnly', 'cachedBackendCapabilities',
    'closeAllCommandSequence', 'confirmationFixtures', 'confirmationRecheckFixtures',
    'finalStateFixtures', 'idempotencyFixture', 'manualProtection', 'modelExecutionCount',
    'networkCallCount', 'orderStatusPolicy', 'pausedReductionFixture', 'previewFixtures',
    'productionGaps', 'realMoneyFixture', 'reconciliationEvidencePolicy', 'snapshotPolicy', 'status',
    'strategyScopeFixture', 'unknownOrderStatusFixture',
  ]
  if (!keysExact(q, topKeys) || q.status !== 'offline_eight_action_preview_and_confirmation_verified_no_execution' ||
      q.modelExecutionCount !== 0 || q.networkCallCount !== 0 ||
      q.allCloseOrdersReduceOnly !== true || !strings(q.productionGaps) || q.productionGaps.length !== 4 ||
      !isObject(matrix) || matrix.actionCount !== 8 || matrix.modelExecutionAllowed !== false ||
      matrix.defaultManualPositionPolicy !== 'excluded_and_untouched' ||
      matrix.requiresRealMoneyConfirmation !== true ||
      !Array.isArray(matrix.actions) || matrix.actions.length !== 8 ||
      !exact(matrix.actions.map(action => action?.action), riskActions) ||
      !matrix.actions.every(action => isObject(action) && text(action.title) &&
        ['none', 'long', 'short', 'both'].includes(action.direction) &&
        ['pausesNewEntries', 'pausesResearch', 'cancelsOpeningOrders', 'closesPositions', 'reduceOnly',
          'requiresProduct', 'stopsStrategies', 'emergency'].every(key => boolean(action[key])))) return false
  const previews = q.previewFixtures
  if (!keysExact(previews, riskActions) ||
      !matrix.actions.every(action => validRiskPreview(previews[action.action], action))) return false
  const closeAll = previews.close_all_strategies
  if (!exact(q.closeAllCommandSequence, closeAll.plannedCommands.map(command => command.kind)) ||
      !exact(q.closeAllCommandSequence, [
        'stop_strategy', 'stop_strategy', 'stop_strategy',
        'cancel_order', 'cancel_order', 'cancel_order',
        'close_position', 'close_position', 'close_position',
      ])) return false
  const snapshot = q.snapshotPolicy
  if (!isObject(snapshot) || snapshot.previewMaxAgeSeconds !== 30 ||
      snapshot.reconciliationMaxAgeSeconds !== 60 || snapshot.rechecksOnConfirmation !== true ||
      !['requiresComplete', 'requiresConnected', 'requiresFreshTimestamps', 'requiresOrdersComplete',
        'requiresPositionsComplete', 'requiresStateDigestMatch', 'requiresStrategiesComplete',
        'requiresVerifiedReconciliation', 'requiresVerifiedSnapshot'].every(key => snapshot[key] === true)) return false
  const orderPolicy = q.orderStatusPolicy
  if (!isObject(orderPolicy) || !exact(orderPolicy.backendStatuses, ['NOTTRADED', 'PARTTRADED', 'SUBMITTING']) ||
      !exact(orderPolicy.terminalStatuses, ['ALLTRADED', 'CANCELLED', 'REJECTED']) ||
      orderPolicy.unknownStatusBlocksPreview !== true || !isObject(orderPolicy.aliases) ||
      !isObject(orderPolicy.fixtureRawStatuses) ||
      orderPolicy.aliases.NEW !== 'NOTTRADED' || orderPolicy.aliases.OPEN !== 'NOTTRADED' ||
      orderPolicy.aliases.PARTIALLY_FILLED !== 'PARTTRADED' || orderPolicy.aliases.SUBMITTED !== 'SUBMITTING' ||
      orderPolicy.fixtureRawStatuses.btcOpen !== 'NOTTRADED' ||
      orderPolicy.fixtureRawStatuses.btcAdd !== 'PARTTRADED' ||
      orderPolicy.fixtureRawStatuses.xauOpen !== 'SUBMITTING') return false
  const manual = q.manualProtection
  if (!isObject(manual) || manual.defaultManualPositionsExcluded !== true ||
      manual.manualTouchedByAnyPreview !== false || manual.takeoverAttemptBlocked !== true ||
      !exact(manual.manualOrderIds, ['demo-order-manual-open']) ||
      !exact(manual.manualPositionIds, ['demo-manual-spy-long']) ||
      !exact(manual.takeoverBlockers, ['manual_position_takeover_forbidden'])) return false
  const confirmation = q.confirmationFixtures
  if (!keysExact(confirmation, riskActions) ||
      !riskActions.every(action => {
        const item = confirmation[action], preview = previews[action]
        return isObject(item) && item.action === action && item.allowed === true &&
          item.environment === 'demo' && item.executed === false && item.networkCalled === false &&
          item.status === 'READY_FOR_SUBMISSION' && item.provenance === 'offline_confirmation_only' &&
          hash(item.authorizationId) && iso(item.confirmedAtUtc) &&
          item.idempotencyKey === preview.idempotencyKey && item.previewId === preview.previewId &&
          item.newRiskAllowedAfter === preview.newRiskAllowedAfter &&
          item.pauseNewEntries === preview.pauseNewEntries &&
          item.reduceOnlyCloseOrders === preview.reduceOnlyCloseOrders &&
          item.stopsStrategies === (preview.strategiesToStop.length > 0) &&
          sameJson(item.plannedCommands, preview.plannedCommands) &&
          Array.isArray(item.targetIds) &&
          item.targetIds.length === item.plannedCommands.length &&
          stringsUnique(item.targetIds) && text(item.snapshotId) &&
          text(item.reconciliationId) && Array.isArray(item.reasons) && item.reasons.length === 0
      })) return false
  const recheck = q.confirmationRecheckFixtures
  if (!keysExact(recheck, ['changedState', 'expiredPreview']) ||
      !['changedState', 'expiredPreview'].every(key => {
        const item = recheck[key], preview = previews.pause_open
        return isObject(item) && item.action === 'pause_open' && item.allowed === false &&
          item.status === 'REFUSED' && item.environment === 'demo' &&
          item.executed === false && item.networkCalled === false &&
          item.provenance === 'offline_confirmation_only' &&
          item.previewId === preview.previewId && item.idempotencyKey === preview.idempotencyKey &&
          text(item.snapshotId) && text(item.reconciliationId) &&
          iso(item.confirmedAtUtc) && hash(item.authorizationId) &&
          item.newRiskAllowedAfter === false && item.pauseNewEntries === true &&
          item.stopsStrategies === false && item.reduceOnlyCloseOrders === false &&
          Array.isArray(item.plannedCommands) && item.plannedCommands.length === 0 &&
          Array.isArray(item.targetIds) && item.targetIds.length === 0 &&
          Array.isArray(item.reasons) && item.reasons.length > 0
      }) ||
      !exact(recheck.changedState.reasons, ['snapshot_state_mismatch', 'reconciliation_state_mismatch']) ||
      !exact(recheck.expiredPreview.reasons, ['preview_expired', 'snapshot_stale', 'snapshot_expired'])) return false
  const states = q.finalStateFixtures
  const stateKeys = [
    'equityUnknown', 'partial', 'reduceOnlyViolation', 'unknown', 'verifiedApplied', 'failed',
    'missingEvidence', 'accountBindingMismatch', 'environmentBindingMismatch',
    'invalidCancelAllTraded', 'invalidCloseCancelled', 'verifiedCancelAllowedNewRisk',
    'excessiveCancelFill', 'latencyFillWithVerifiedRereconciliation',
    'latencyFillWithoutRereconciliation',
  ]
  const closeAllStates = new Set([
    'equityUnknown', 'partial', 'reduceOnlyViolation', 'unknown',
    'verifiedApplied', 'failed', 'missingEvidence',
  ])
  const cancelStates = new Set([
    'invalidCancelAllTraded', 'verifiedCancelAllowedNewRisk', 'excessiveCancelFill',
    'latencyFillWithVerifiedRereconciliation', 'latencyFillWithoutRereconciliation',
  ])
  const alternateBindingStates = new Set([
    'accountBindingMismatch', 'environmentBindingMismatch', 'invalidCloseCancelled',
  ])
  if (!keysExact(states, stateKeys) || !stateKeys.every(key => {
    const state = states[key]
    const expectedPreview = cancelStates.has(key) ? previews.cancel_unfilled_open_orders.previewId
      : alternateBindingStates.has(key) ? states.accountBindingMismatch?.previewId : closeAll.previewId
    const expectedAuth = cancelStates.has(key) ? confirmation.cancel_unfilled_open_orders.authorizationId
      : alternateBindingStates.has(key) ? states.accountBindingMismatch?.authorizationId
        : confirmation.close_all_strategies.authorizationId
    return isObject(state) && state.executionPerformedByModel === false &&
      state.networkCalled === false && state.previewId === expectedPreview &&
      state.authorizationId === expectedAuth && hash(state.previewId) && hash(state.authorizationId) &&
      boolean(state.blocked) && boolean(state.automaticRetryAllowed) &&
      boolean(state.manualRetryAllowed) && boolean(state.manualReviewRequired) &&
      boolean(state.newRiskAllowed) && boolean(state.retryRequiresReconciliation) &&
      Array.isArray(state.reasons) && state.reasons.every(text)
  }) || !closeAllStates.size || !cancelStates.size || !alternateBindingStates.size ||
      states.accountBindingMismatch.previewId !== states.environmentBindingMismatch.previewId ||
      states.accountBindingMismatch.previewId !== states.invalidCloseCancelled.previewId ||
      states.accountBindingMismatch.authorizationId !== states.environmentBindingMismatch.authorizationId ||
      states.accountBindingMismatch.authorizationId !== states.invalidCloseCancelled.authorizationId ||
      states.verifiedApplied.status !== 'VERIFIED_APPLIED' || states.verifiedApplied.blocked !== false ||
      states.equityUnknown.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.partial.status !== 'PARTIAL_PENDING_RECONCILIATION' ||
      states.reduceOnlyViolation.status !== 'BLOCKED_REDUCE_ONLY_VIOLATION' ||
      states.unknown.status !== 'BLOCKED_UNKNOWN_FINAL_STATUS' ||
      states.failed.status !== 'FAILED_MANUAL_REVIEW' ||
      states.missingEvidence.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.accountBindingMismatch.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.environmentBindingMismatch.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.invalidCancelAllTraded.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.invalidCloseCancelled.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.verifiedCancelAllowedNewRisk.status !== 'VERIFIED_APPLIED' ||
      states.excessiveCancelFill.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.latencyFillWithVerifiedRereconciliation.status !== 'VERIFIED_APPLIED' ||
      states.latencyFillWithoutRereconciliation.status !== 'BLOCKED_UNVERIFIED_FINAL_EVIDENCE' ||
      states.missingEvidence.evidenceVerified !== false ||
      states.accountBindingMismatch.evidenceVerified !== false ||
      states.environmentBindingMismatch.evidenceVerified !== false ||
      states.invalidCancelAllTraded.evidenceVerified !== false ||
      states.invalidCloseCancelled.evidenceVerified !== false ||
      states.verifiedCancelAllowedNewRisk.evidenceVerified !== true ||
      states.excessiveCancelFill.evidenceVerified !== false ||
      states.latencyFillWithVerifiedRereconciliation.evidenceVerified !== true ||
      states.latencyFillWithoutRereconciliation.evidenceVerified !== false ||
      states.verifiedCancelAllowedNewRisk.blocked !== false ||
      states.verifiedCancelAllowedNewRisk.newRiskAllowed !== true ||
      states.latencyFillWithVerifiedRereconciliation.blocked !== false ||
      states.latencyFillWithVerifiedRereconciliation.newRiskAllowed !== true ||
      states.latencyFillWithoutRereconciliation.blocked !== true ||
      states.latencyFillWithoutRereconciliation.newRiskAllowed !== false ||
      states.excessiveCancelFill.blocked !== true ||
      states.excessiveCancelFill.newRiskAllowed !== false ||
      states.verifiedCancelAllowedNewRisk.orderEvidenceCount !== 3 ||
      states.verifiedCancelAllowedNewRisk.targetEvidenceCount !== 3 ||
      states.latencyFillWithVerifiedRereconciliation.orderEvidenceCount !== 3 ||
      states.latencyFillWithVerifiedRereconciliation.targetEvidenceCount !== 3 ||
      states.unknown.evidenceVerified !== undefined ||
      states.partial.evidenceVerified !== true ||
      states.partial.manualRetryAllowed !== true ||
      states.partial.retryRequiresReconciliation !== true ||
      states.failed.manualRetryAllowed !== true ||
      states.failed.retryRequiresReconciliation !== true ||
      states.partial.orderEvidenceCount !== 6 || states.partial.targetEvidenceCount !== 9 ||
      states.failed.orderEvidenceCount !== 6 || states.failed.targetEvidenceCount !== 9 ||
      states.verifiedApplied.orderEvidenceCount !== 6 || states.verifiedApplied.targetEvidenceCount !== 9 ||
      states.partial.remainingTargets !== 8 || states.failed.remainingTargets !== 9 ||
      states.verifiedApplied.remainingTargets !== 0 || states.verifiedCancelAllowedNewRisk.remainingTargets !== 0 ||
      states.latencyFillWithVerifiedRereconciliation.remainingTargets !== 0 ||
      !stateKeys.filter(key => states[key].blocked).every(key => states[key].newRiskAllowed === false) ||
      ![...cancelStates].every(key => isObject(states[key]) &&
        strings(states[key].latencyFillOrderIds) &&
        boolean(states[key].positionRiskReconciliationRequired) &&
        boolean(states[key].positionRiskReconciliationVerified) &&
        (states[key].positionRiskReconciliationId === null ||
          text(states[key].positionRiskReconciliationId)) &&
        (!states[key].positionRiskReconciliationRequired
          ? states[key].positionRiskReconciliationVerified === false &&
            states[key].positionRiskReconciliationId === null
          : states[key].positionRiskReconciliationVerified ===
            text(states[key].positionRiskReconciliationId))) ||
      !exact(states.verifiedCancelAllowedNewRisk.latencyFillOrderIds, []) ||
      states.verifiedCancelAllowedNewRisk.positionRiskReconciliationRequired !== false ||
      !exact(states.excessiveCancelFill.latencyFillOrderIds, []) ||
      states.excessiveCancelFill.positionRiskReconciliationRequired !== false ||
      !exact(states.latencyFillWithVerifiedRereconciliation.latencyFillOrderIds, ['demo-order-btc-add']) ||
      !text(states.latencyFillWithVerifiedRereconciliation.positionRiskReconciliationId) ||
      !exact(states.latencyFillWithoutRereconciliation.latencyFillOrderIds, ['demo-order-btc-add']) ||
      states.latencyFillWithoutRereconciliation.positionRiskReconciliationId !== null ||
      !exact(states.accountBindingMismatch.reasons, ['final_state_account_mismatch']) ||
      !exact(states.environmentBindingMismatch.reasons, ['final_state_environment_mismatch']) ||
      !exact(states.invalidCancelAllTraded.reasons, [
        'cancel_order_alltraded_contradiction:order:demo-order-btc-add',
      ]) ||
      !exact(states.invalidCloseCancelled.reasons, [
        'close_position_terminal_not_applied:position:demo-btc-long',
      ]) ||
      !exact(states.excessiveCancelFill.reasons, [
        'order_evidence_filled_quantity_exceeds_quantity:order:demo-order-btc-add',
        'order_evidence_canceled_quantity_mismatch:order:demo-order-btc-add',
      ]) ||
      !exact(states.latencyFillWithoutRereconciliation.reasons, [
        'cancel_latency_fill_requires_position_risk_reconciliation:demo-order-btc-add',
        'position_risk_reconciliation_missing',
      ]) ||
      !exact(states.latencyFillWithVerifiedRereconciliation.reasons, []) ||
      !exact(states.equityUnknown.reasons, [
        'equity_evidence_unverified', 'equity_evidence_value_invalid',
      ]) ||
      !exact(states.missingEvidence.reasons, [
        'final_state_account_id_missing', 'final_state_environment_missing',
        'final_evidence_incomplete', 'final_observation_timestamp_missing',
        'target_evidence_missing', 'order_evidence_missing',
        'equity_evidence_missing', 'applied_status_target_contradiction',
      ])) return false
  const paused = q.pausedReductionFixture
  const scope = q.strategyScopeFixture
  const unknown = q.unknownOrderStatusFixture
  const accountIsolation = q.accountIsolationFixture
  const evidencePolicy = q.reconciliationEvidencePolicy
  if (!isObject(paused) || paused.beforePaused !== true || paused.stillPaused !== true ||
      paused.finalNewRiskAllowed !== false || paused.previewNewRiskAllowedAfter !== false ||
      !isObject(scope) || scope.excludedRealStrategy !== 'fixture-real-extra' ||
      !exact(scope.excludedStrategyIds, ['fixture-real-extra']) ||
      scope.includedDemoStrategy !== 'fixture-demo-extra' ||
      !sameSet(scope.strategiesToStop, [
        'fixture-demo-extra', 'strategy:demo-btc-long',
        'strategy:demo-btc-short', 'strategy:demo-xau-short',
      ]) || !isObject(unknown) || unknown.allowed !== false ||
      !exact(unknown.blockers, ['unknown_order_status:demo-order-unknown-status:MYSTERY_STATE']) ||
      !Array.isArray(unknown.unknownOrderStatuses) || unknown.unknownOrderStatuses.length !== 1 ||
      !isObject(unknown.unknownOrderStatuses[0]) ||
      unknown.unknownOrderStatuses[0].orderId !== 'demo-order-unknown-status' ||
      unknown.unknownOrderStatuses[0].rawStatus !== 'MYSTERY_STATE' ||
      !isObject(accountIsolation) || accountIsolation.allowed !== false ||
      !exact(accountIsolation.blockers, ['account_mismatch', 'reconciliation_account_mismatch']) ||
      accountIsolation.snapshotAccountId !== 'fixture-account-demo' ||
      accountIsolation.reconciliationAccountId !== 'fixture-account-other' ||
      accountIsolation.snapshotAccountId === accountIsolation.reconciliationAccountId ||
      !keysExact(evidencePolicy, [
        'bindsEachTargetOrderAndEquityEvidenceContext',
        'bindsFinalStateToAuthorizationAccountAndEnvironment',
        'blockedResultNeverAllowsNewRisk', 'duplicateEvidenceCannotVerify',
        'positionRiskRereconciliationProofValidated',
        'requiresActionSpecificTerminalStatus', 'requiresCancelFinalFilledQuantity',
        'requiresCancelFinallyCancelled', 'requiresCancelPreviewFilledQuantity',
        'requiresCancelQuantityConservation',
        'requiresCloseFinallyAllTradedWithFullFill', 'requiresCompleteOrderEvidence',
        'requiresExactOneToOneOrderEvidence', 'requiresExactOneToOneTargetEvidence',
        'requiresPositionRiskRereconciliationAfterLatencyFill',
        'requiresPositionSideAndReduceOnlyEvidence', 'requiresQuantityMatch',
        'requiresUniqueOrderIds', 'requiresUniqueTargetIds',
        'requiresVerifiedFreshEquityEvidence',
        'validatesAuthorizationActionAndCommandMetadataConsistency',
      ]) || !allTrue(evidencePolicy)) return false
  const real = q.realMoneyFixture
  const idem = q.idempotencyFixture
  const capabilities = q.cachedBackendCapabilities
  return isObject(real) && real.previewAllowed === true &&
    isObject(real.withExplicitConfirmation) && real.withExplicitConfirmation.allowed === true &&
    real.withExplicitConfirmation.executed === false && real.withExplicitConfirmation.networkCalled === false &&
    real.withExplicitConfirmation.status === 'READY_FOR_SUBMISSION' &&
    real.withExplicitConfirmation.newRiskAllowedAfter === true &&
    strings(real.withExplicitConfirmation.targetIds) &&
    Array.isArray(real.withExplicitConfirmation.plannedCommands) &&
    isObject(real.withoutExplicitConfirmation) && real.withoutExplicitConfirmation.allowed === false &&
    real.withoutExplicitConfirmation.executed === false && real.withoutExplicitConfirmation.networkCalled === false &&
    exact(real.withoutExplicitConfirmation.reasons, ['real_money_confirmation_required']) &&
    real.withoutExplicitConfirmation.status === 'REFUSED' &&
    Array.isArray(real.withoutExplicitConfirmation.plannedCommands) &&
    real.withoutExplicitConfirmation.plannedCommands.length === 0 &&
    isObject(idem) && idem.changedStatePreviewIdDifferent === true &&
    idem.sameIdempotencyKey === true && idem.sameStatePreviewIdEqual === true &&
    isObject(capabilities) && strings(capabilities.existingActions) &&
    strings(capabilities.missingActions) && capabilities.existingActions.length === 5 &&
    capabilities.missingActions.length === 8
}

function validHealthSnapshot(snapshot, expectedStatus) {
  if (!isObject(snapshot) || snapshot.overallStatus !== expectedStatus ||
      !Array.isArray(snapshot.checks) || snapshot.checks.length !== 14 ||
      !exact(snapshot.checks.map(check => check?.key), healthSignals) ||
      !isObject(snapshot.counts) || !keysExact(snapshot.counts, ['degraded', 'down', 'healthy', 'stale', 'unknown']) ||
      !strings(snapshot.staleFields) || !strings(snapshot.unknownFields)) return false
  const statuses = ['HEALTHY', 'DEGRADED', 'STALE', 'DOWN', 'UNKNOWN']
  const counts = { healthy: 0, degraded: 0, stale: 0, down: 0, unknown: 0 }
  if (!snapshot.checks.every(check => isObject(check) && text(check.label) &&
      boolean(check.critical) && (check.source === null || text(check.source)) &&
      positive(check.maxAgeSeconds) && Object.hasOwn(check, 'value'))) return false
  for (const check of snapshot.checks) {
    if (!statuses.includes(check.status)) return false
    counts[check.status.toLowerCase()] += 1
    if (check.status === 'UNKNOWN' && (check.observedAtUtc !== null || check.ageSeconds !== null ||
        !text(check.reason))) return false
    if (check.status !== 'UNKNOWN') {
      const emptyValue = check.value === null || check.value === '' ||
        (isObject(check.value) && Object.keys(check.value).length === 0)
      if (emptyValue || !iso(check.observedAtUtc) || !nonnegative(check.ageSeconds) ||
          !text(check.source)) return false
    }
    if (check.observedAtUtc !== null && !iso(check.observedAtUtc)) return false
    if (check.ageSeconds !== null && !nonnegative(check.ageSeconds)) return false
  }
  if (!Object.keys(counts).every(key => snapshot.counts[key] === counts[key])) return false
  return exact(snapshot.staleFields, snapshot.checks.filter(check => check.status === 'STALE').map(check => check.key)) &&
    exact(snapshot.unknownFields, snapshot.checks.filter(check => check.status === 'UNKNOWN').map(check => check.key))
}

function validRecoveryFixture(value) {
  return isObject(value) && text(value.activeEnvironment) &&
    isObject(value.demo) && isObject(value.live) &&
    boolean(value.demo.authorizationVerified) && boolean(value.demo.reconcileFirst) &&
    boolean(value.demo.reconciliationVerified) && boolean(value.demo.resumeAllowed) &&
    strings(value.demo.blockers) && boolean(value.live.independentAuthorizationRequired) &&
    boolean(value.live.authorizationVerified) && boolean(value.live.reconcileFirst) &&
    boolean(value.live.reconciliationVerified) && boolean(value.live.resumeAllowed) &&
    strings(value.live.blockers) && value.duplicateOrdersAllowed === false &&
    value.executed === false && value.fabricateMissedTrades === false &&
    value.networkCalled === false && value.pendingOrdersMustReconcileByClientOrderId === true &&
    value.windowsAutoStartEnabled === false &&
    exact(value.steps, [
      'restore_market_data', 'resume_research', 'resume_shadow_observation',
      'reconcile_pending_intents_before_resubmission',
    ])
}

function validQ57(q) {
  if (!isObject(q) || q.status !== 'offline_health_policy_verified_live_telemetry_unknown' ||
      text(q.productionGap) === false || !exact(q.requiredSignals, healthSignals) ||
      !exact(q.staleSignals, ['market_collection', 'latest_candle', 'research_queue', 'disk']) ||
      !exact(q.unknownSignals, [
        'websocket', 'strategy_computation', 'reconciliation', 'running_strategies', 'ai_service',
        'cpu', 'memory', 'successful_backup', 'version', 'restarts_and_exceptions',
      ]) || !validHealthSnapshot(q.actualSnapshot, 'UNKNOWN') ||
      q.actualSnapshot.provenance !== 'deterministic_health_policy_input_not_live_probe' ||
      !keysExact(q.healthFixtures, ['criticalDown', 'fresh', 'missingField', 'missingStatusAndEmptyValue', 'stale']) ||
      !validHealthSnapshot(q.healthFixtures.criticalDown, 'DOWN') ||
      !validHealthSnapshot(q.healthFixtures.fresh, 'HEALTHY') ||
      !validHealthSnapshot(q.healthFixtures.missingField, 'UNKNOWN') ||
      !validHealthSnapshot(q.healthFixtures.missingStatusAndEmptyValue, 'UNKNOWN') ||
      !validHealthSnapshot(q.healthFixtures.stale, 'STALE')) return false
  const actual = q.actualSnapshot
  if (actual.counts.healthy !== 0 || actual.counts.degraded !== 0 || actual.counts.down !== 0 ||
      actual.counts.stale !== 4 || actual.counts.unknown !== 10 ||
      !actual.checks.filter(check => check.status === 'UNKNOWN').every(check =>
        check.source === null && check.value === null && check.reason === 'missing_observation') ||
      iso(actual.asOfBeijing) === false || iso(actual.asOfUtc) === false ||
      !isObject(q.cachedEvidence) || q.cachedEvidence.windowsAutoStartEnabled !== false ||
      q.cachedEvidence.guardedBootRequiresZeroActiveSessions !== true ||
      q.cachedEvidence.roundFourPromotionApproved !== false ||
      q.cachedEvidence.roundThreeSchedulerDaemonRunning !== false) return false
  const local = q.localSnapshot
  if (!isObject(local) || local.accountCount !== 7 || local.active !== false ||
      local.staleAtReport !== true || !positive(local.ageSecondsAtReport) ||
      !iso(local.atUtc) || !hash(local.fileSha256) || !positive(local.freeBytes) ||
      !isObject(local.jobs) || Object.keys(local.jobs).length !== 7) return false
  const missingStatus = q.healthFixtures.missingStatusAndEmptyValue
  if (missingStatus.counts.unknown !== 3 ||
      !exact(missingStatus.unknownFields, ['cpu', 'memory', 'disk']) ||
      missingStatus.checks.find(check => check.key === 'cpu')?.value !== 'fixture_ok' ||
      missingStatus.checks.find(check => check.key === 'cpu')?.reason !== 'missing_reported_status' ||
      missingStatus.checks.find(check => check.key === 'memory')?.value !== '' ||
      missingStatus.checks.find(check => check.key === 'disk')?.value === null ||
      missingStatus.checks.find(check => check.key === 'disk')?.reason !== 'missing_or_empty_value') return false
  return keysExact(q.recoveryFixtures, [
    'demoVerifiedAndAuthorized', 'demoWithoutReconciliation',
    'liveVerifiedAndAuthorized', 'liveVerifiedButUnauthorized',
  ]) && Object.values(q.recoveryFixtures).every(validRecoveryFixture) &&
    q.recoveryFixtures.demoVerifiedAndAuthorized.demo.resumeAllowed === true &&
    q.recoveryFixtures.demoVerifiedAndAuthorized.live.resumeAllowed === false &&
    q.recoveryFixtures.demoWithoutReconciliation.demo.resumeAllowed === false &&
    q.recoveryFixtures.liveVerifiedAndAuthorized.live.resumeAllowed === true &&
    q.recoveryFixtures.liveVerifiedButUnauthorized.live.resumeAllowed === false
}

function validQ58(q) {
  const matrix = q?.matrix
  if (!isObject(q) || q.status !== 'offline_visual_policy_matrix_complete_browser_acceptance_unverified' ||
      q.browserAcceptanceVerified !== false || q.visualRegressionRun !== false ||
      !strings(q.productionGaps) || q.productionGaps.length !== 10 ||
      !isObject(matrix) || matrix.browserAcceptanceVerified !== false ||
      matrix.checkCount !== 11 || !Array.isArray(matrix.checks) || matrix.checks.length !== 11 ||
      !exact(matrix.checks.map(check => check?.key), visualChecks) ||
      matrix.existingCount !== 1 || matrix.partialCount !== 9 || matrix.missingCount !== 1 ||
      !Array.isArray(matrix.gaps) || matrix.gaps.length !== 10 ||
      !Array.isArray(matrix.viewports) || matrix.viewports.length !== 6) return false
  if (!matrix.checks.every(check => isObject(check) && text(check.requirement) &&
      text(check.acceptanceTest) && strings(check.evidence) && check.evidence.length > 0 &&
      ['existing', 'partial', 'missing'].includes(check.status) &&
      (check.status === 'existing' ? check.gap === null : text(check.gap)))) return false
  if (matrix.checks.filter(check => check.status === 'existing').length !== matrix.existingCount ||
      matrix.checks.filter(check => check.status === 'partial').length !== matrix.partialCount ||
      matrix.checks.filter(check => check.status === 'missing').length !== matrix.missingCount) return false
  const policy = q.policy
  return isObject(policy) && policy.brand === 'CoinScope' &&
    exact(policy.mainNavigation, ['交易工作台', '量化研究', '自动交易', '收益分析', '系统管理']) &&
    policy.minimumViewportWidth === 320 && policy.reducedMotion === true &&
    exact(policy.requiredChartActions, ['drag', 'zoom', 'fullscreen', 'reset_view']) &&
    exact(policy.requiredMoneyFormat, ['amount', 'percentage']) &&
    exact(policy.requiredStateLabels, ['environment', 'actualUpdateTime', 'stale', 'errorReason', 'remedy']) &&
    exact(policy.requiredTableActions, ['sticky_header', 'sort', 'filter']) &&
    exact(policy.requiredThemes, ['light', 'dark']) &&
    matrix.viewports.every(viewport => isObject(viewport) && text(viewport.key) &&
      text(viewport.label) && positive(viewport.width) && positive(viewport.height))
}

function validData(data) {
  if (!isObject(data) || data.databaseAccessAttempted !== false ||
      data.liveTradingAttempted !== false || data.networkAccessAttempted !== false ||
      data.serverAccessAttempted !== false || data.verifiedFrames !== true ||
      data.timezone !== 'Asia/Shanghai' || !iso(data.reportAsOf) || !iso(data.reportAsOfUtc) ||
      Date.parse(data.reportAsOf) !== Date.parse(data.reportAsOfUtc) ||
      !hash(data.baseSha256) || !hash(data.framesFileSha256) || !hash(data.framesSha256) ||
      data.source !== 'output/v12-local/round2/frames.json') return false
  const boundary = data.accountBoundary
  if (!isObject(boundary) || ![
    'accountBalancesVerified', 'accountPositionsVerified', 'demoAccountVerified',
    'exchangeAccountVerified', 'exchangeLeverageVerified', 'exchangeOrdersVerified',
    'shadowRuntimeVerified',
  ].every(key => boundary[key] === false) ||
      boundary.availableBalanceUsdt !== null || boundary.equityUsdt !== null ||
      boundary.marginUsedUsdt !== null) return false
  if (!keysExact(data.assets, ['BTC', 'QQQ', 'SPY', 'XAU']) ||
      !Object.values(data.assets).every(asset => isObject(asset) && asset.eligible === false &&
        asset.state === 'live' && text(asset.instrument) && text(asset.permission) &&
        positive(asset.lot) && positive(asset.minimum) && positive(asset.minNotional) &&
        positive(asset.tick) && positive(asset.unit) && positive(asset.funding) &&
        positive(asset.quoteAt) && nonnegative(asset.spreadBps))) return false
  if (!keysExact(data.periods, ['15m', '1D', '1H', '1W', '4H']) ||
      !Object.values(data.periods).every(period => isObject(period) && positiveCount(period.count) &&
        positiveCount(period.start) && positiveCount(period.end) && period.end > period.start &&
        iso(period.startUtc) && iso(period.endUtc) && hash(period.sha256) &&
        Date.parse(period.startUtc) === period.start && Date.parse(period.endUtc) === period.end) ||
      data.periods['4H'].sha256 !== data.baseSha256) return false
  const roundFour = data.roundFour, roundThree = data.roundThree, roundTwo = data.roundTwo
  if (!isObject(roundFour) || roundFour.schemaVersion !== 'V12.4-round4-2' ||
      roundFour.id !== roundFour.fingerprint || !hash(roundFour.id) ||
      !hash(roundFour.fileSha256) || !hash(roundFour.manifestSha256) ||
      roundFour.summary?.promotion !== false || roundFour.summary?.failClosed !== true ||
      roundFour.summary?.exchangeAccountVerified !== false || roundFour.summary?.accountPositionsVerified !== false ||
      !isObject(roundThree) || !['V12.3-round3-3','V12.3-round3-4'].includes(roundThree.schemaVersion) ||
      roundThree.id !== roundThree.fingerprint || !hash(roundThree.id) ||
      roundThree.summary?.promotion !== false || roundThree.summary?.costGatePassed !== 0 ||
      !isObject(roundTwo) || roundTwo.version !== 'V12.2' || !hash(roundTwo.id) ||
      roundTwo.rows !== 29 || roundTwo.grades?.C !== 20) return false
  const local = data.localSnapshot
  return isObject(local) && local.local === true && local.active === false && local.stale === false &&
    local.accountCount === undefined && Array.isArray(local.accounts) && local.accounts.length === 7 &&
    iso(local.atUtc) && positive(local.at) && positive(local.feed) && positive(local.freeBytes) &&
    hash(local.fileSha256) && local.jobCount === 7 && isObject(local.jobs) &&
    Object.keys(local.jobs).length === 7 && isObject(local.audit) &&
    local.audit.gaps === 18 && local.audit.orders === 5
}

function validKeyResults(report) {
  const key = report.summary.keyResults
  const q47 = report.q47Workbench, q48 = report.q48AutoTrading, q49 = report.q49StrategyDetail
  const q50 = report.q50DecisionTrace, q51 = report.q51ChartLayers, q52 = report.q52IncomeCenter
  const q53 = report.q53AiResearch, q54 = report.q54OperatingReports, q55 = report.q55Notifications
  const q56 = report.q56RiskControls, q57 = report.q57ServerHealth, q58 = report.q58VisualSystem
  return key.actualAiTaskCount === q53.actualAiTasks.length &&
    key.aiFixtureStageCount === q53.taskLedgerFixture.stages.length &&
    key.aiReportedCalls === q53.actualAiState.calls &&
    key.cachedRoundThreeDecisionCount === q50.cachedRoundThreeDecisions.length &&
    key.chartCachedMarkerCount === q51.cachedMarkerCount &&
    key.chartDefaultLayerCount === q51.defaultEnabledLayers.length &&
    key.chartFixtureMarkerCount === q51.fixtureMarkerCount &&
    key.chartLayerCount === q51.matrix.layers.length &&
    key.dailyReportOnSchedule === q54.dailyReportFixture.window.onSchedule &&
    key.dailyReportTradeCount === q54.dailyReportFixture.tradeCount &&
    key.decisionFixtureCount === q50.decisionFixtures.length &&
    key.decisionHistoricalRecomputeMatch === q50.historicalRecompute.matchesStoredTrace &&
    key.defaultEnvironment === q48.defaultEnvironment &&
    key.environmentCount === q48.environmentCount &&
    key.environmentSwitchNeverStarts === q48.switchNeverStartsStrategy &&
    key.environmentSwitchPreservesSessions === q48.switchNeverChangesRunningSessions &&
    key.healthActualUnknown === (q57.actualSnapshot.overallStatus === 'UNKNOWN') &&
    key.healthRecoveryLiveAuthorizationRequired ===
      q57.recoveryFixtures.liveVerifiedAndAuthorized.live.independentAuthorizationRequired &&
    key.healthStaleSignalCount === q57.staleSignals.length &&
    key.healthUnknownSignalCount === q57.unknownSignals.length &&
    near(key.incomeAttributionResidualUsdt, q52.fixture.attribution.attributionResidualUsdt, 1e-12) &&
    key.incomeCalendarDays === q52.fixture.calendar.length &&
    near(key.incomeFixtureNetPnlUsdt, q52.fixture.periods.cumulative.netPnlUsdt) &&
    key.incomePeriods === Object.keys(q52.fixture.periods).length &&
    key.modelExecutionCount === q56.modelExecutionCount &&
    key.networkCallCount === q56.networkCallCount &&
    key.noTradeReasonKnown === q54.noTradeReportFixture.noTradeReasonKnown &&
    key.notificationDeduplicated === q55.dedupeFixture.duplicateDeduplicated &&
    key.notificationRecoveryLinked === q55.recoveryFixture.recoveryCreated &&
    key.notificationRedactionPassed === q55.redactionFixture.sensitiveValuesExcluded &&
    key.notificationSeverityCount === Object.keys(q55.severityMap).length &&
    key.riskActionCount === q56.actionMatrix.actions.length &&
    key.riskConfirmationCount === Object.keys(q56.confirmationFixtures).length &&
    key.riskManualPositionsProtected === true &&
    q56.manualProtection.manualTouchedByAnyPreview === false &&
    key.riskModelExecutionCount === q56.modelExecutionCount &&
    key.riskPreviewCount === Object.keys(q56.previewFixtures).length &&
    key.riskUnknownFinalBlocked === q56.finalStateFixtures.unknown.blocked &&
    key.strategyInvalidTraceRejected === q49.invalidTraceFixtures.every(item => item.rejected) &&
    key.strategyOrderTraceable === q49.orderTraceFixture.trace.traceable &&
    key.visualBrowserAcceptanceVerified === q58.browserAcceptanceVerified &&
    key.visualCheckCount === q58.matrix.checkCount &&
    key.visualGapCount === q58.productionGaps.length &&
    key.weeklyReportOnSchedule === q54.weeklyReportFixture.window.onSchedule &&
    key.weeklyReportTradeCount === q54.weeklyReportFixture.tradeCount &&
    key.workbenchCurrentDataAvailablePanels === q47.currentDataAvailability.availableCount &&
    key.workbenchCurrentUiPresentPanels === q47.currentUiSummary.presentPanelCount &&
    key.workbenchFixturePanelCount === q47.fixtureCoverage.availableCount
}

function validSummary(summary, report) {
  if (!isObject(summary) || !text(summary.decision) || !exact(summary.items, qItems) ||
      summary.mode !== 'offline' || summary.promotion !== false ||
      !Array.isArray(summary.promoted) || summary.promoted.length !== 0 ||
      summary.liveOperationalVerified !== false || summary.operationalCompliance !== false ||
      summary.offlineFixturesAreLiveEvidence !== false ||
      !keysExact(summary.permissions, permissionKeys) || !allTrue(Object.fromEntries(
        permissionKeys.map(key => [key, summary.permissions[key] === false]))) ||
      !Array.isArray(summary.offlineFixturesUsed) || summary.offlineFixturesUsed.length !== 12 ||
      !strings(summary.offlineFixturesUsed) || !isObject(summary.keyResults)) return false
  const expectedKeys = [
    'actualAiTaskCount', 'aiFixtureStageCount', 'aiReportedCalls', 'cachedRoundThreeDecisionCount',
    'chartCachedMarkerCount', 'chartDefaultLayerCount', 'chartFixtureMarkerCount', 'chartLayerCount',
    'dailyReportOnSchedule', 'dailyReportTradeCount', 'decisionFixtureCount',
    'decisionHistoricalRecomputeMatch', 'defaultEnvironment', 'environmentCount',
    'environmentSwitchNeverStarts', 'environmentSwitchPreservesSessions', 'healthActualUnknown',
    'healthRecoveryLiveAuthorizationRequired', 'healthStaleSignalCount', 'healthUnknownSignalCount',
    'incomeAttributionResidualUsdt', 'incomeCalendarDays', 'incomeFixtureNetPnlUsdt', 'incomePeriods',
    'modelExecutionCount', 'networkCallCount', 'noTradeReasonKnown', 'notificationDeduplicated',
    'notificationRecoveryLinked', 'notificationRedactionPassed', 'notificationSeverityCount',
    'riskActionCount', 'riskConfirmationCount', 'riskManualPositionsProtected',
    'riskModelExecutionCount', 'riskPreviewCount', 'riskUnknownFinalBlocked',
    'strategyInvalidTraceRejected', 'strategyOrderTraceable', 'visualBrowserAcceptanceVerified',
    'visualCheckCount', 'visualGapCount', 'weeklyReportOnSchedule', 'weeklyReportTradeCount',
    'workbenchCurrentDataAvailablePanels', 'workbenchCurrentUiPresentPanels', 'workbenchFixturePanelCount',
  ]
  return keysExact(summary.keyResults, expectedKeys) && validKeyResults(report) &&
    summary.keyResults.modelExecutionCount === 0 && summary.keyResults.networkCallCount === 0 &&
    summary.keyResults.riskModelExecutionCount === 0 && summary.keyResults.riskPreviewCount === 8 &&
    summary.keyResults.actualAiTaskCount === 0 && summary.keyResults.aiReportedCalls === 0
}

function validUnsafe(report) {
  return validMetadata(report) && validData(report.data) &&
    validQ47(report.q47Workbench) && validQ48(report.q48AutoTrading) &&
    validQ49(report.q49StrategyDetail) && validQ50(report.q50DecisionTrace) &&
    validQ51(report.q51ChartLayers) && validQ52(report.q52IncomeCenter) &&
    validQ53(report.q53AiResearch) && validQ54(report.q54OperatingReports) &&
    validQ55(report.q55Notifications) && validQ56(report.q56RiskControls) &&
    validQ57(report.q57ServerHealth) && validQ58(report.q58VisualSystem) &&
    validSummary(report.summary, report)
}

export function validRoundFiveReport(report) {
  try {
    return hasDenseArrays(report) && validUnsafe(report)
  } catch {
    return false
  }
}
