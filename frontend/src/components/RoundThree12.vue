<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import api from '../utils/api'

const props = defineProps({ offlineReport: Object })
const embedded = props.offlineReport !== undefined
const latest = shallowRef(null)
const loading = ref(false)
const error = ref('')
const sizeChoice = ref('BTC')
const fundingChoice = ref('BTC')
const leadChoice = ref('btcLeadsQqq')
const choice = ref(null)
const factorFilter = ref('all')
const factorChoice = ref(null)

const symbols = ['BTC', 'XAU', 'QQQ', 'SPY']
const frames = ['15m', '1H', '4H', '1D', '1W']
const budgetScenarios = [.5, 1, 2]
const opportunityRates = [0, .03, .05, .08]
const opportunityRateKeys = ['0%', '3%', '5%', '8%']
const roleControls = { weekly: 'ablateWeekly', daily: 'ablateDaily', hourly: 'ablateHourly', liquidity: 'ablateLiquidity' }
const portfolioCapabilities = ['canApproveReduceOrReject', 'explicitTriggeredAndCostGateRequired',
  'multiProduct', 'perProductLeverageInvariant', 'recomputesAndValidatesPlannedRisk',
  'sameProductOppositeSides', 'sharedGrossLongShortNetRiskBudgets', 'unknownSizingFailsClosed']
const schedulerCadences = ['realtime', '15m', '1H', '4H', 'daily', 'weekly', 'monthly']
const costKeys = ['costBps', 'costUsdtAtRisk1', 'fundingBps', 'grossBps', 'hitRate', 'netBps',
  'netUsdtAtRisk1', 'observations', 'priceBps', 'trades']
const timeframeKeys = ['costUsdt', 'endingEquityUsdt', 'fundingUsdt', 'grossUsdt', 'hitRate',
  'maxClosedDrawdownUsdt', 'netUsdt', 'trades']
const scoreKeys = ['correlationPenalty', 'dailyEdge', 'edgeRatio', 'holdingPenalty', 'liquidity',
  'marginalRiskPenalty', 'reliability', 'spreadPenalty']
const names = { BTC: '比特币', XAU: '黄金', QQQ: '纳指 ETF', SPY: '标普 500 ETF' }
const gradeNames = { S: '待人工审批', A: '优先模拟', B: '初步观察', C: '限制投入', D: '暂停研究', X: '数据不足' }
const categoryNames = {
  price: '价格', price_action: '价格行为', statistical: '统计规律', funding: '资金费',
  derivatives: '衍生品', microstructure: '微观结构', cross_market: '跨市场',
  session: '交易时段', event: '宏观事件',
}
const roleMeta = [
  { key: '1W', role: 'weekly', title: '长期方向', detail: '周线判断长期方向' },
  { key: '1D', role: 'daily', title: '环境与风险', detail: '日线判断市场环境和风险' },
  { key: '4H', role: 'opportunity4H', title: '核心机会', detail: '4H 寻找核心机会', core: true },
  { key: '1H', role: 'hourly', title: '入出场确认', detail: '1H 确认入场与退出' },
  { key: '15m', role: 'liquidity15m', title: '流动性与成本', detail: '15m 核验流动性和执行成本' },
]
const gateNames = { weeklyDirection: '1W', dailyRisk: '1D', hourlyConfirmation: '1H', liquidity15m: '15m' }
const stageMeta = {
  ai_proposal: { title: 'AI 提案', note: '只生成结构化研究提案；字段、白名单与权限先受 schema 约束。' },
  rule_check: { title: '规则检查', note: '校验提案结构和安全公式函数，不执行任意代码。' },
  isolated_replay: { title: '隔离回测', note: '用统一数据、成本和成交约束独立复现，不接触账户。' },
  independent_oos: { title: '样本外验证', note: '冻结参数后验证，保留失败记录，不能事后挑样。' },
  adversarial_audit: { title: '反方审计', note: '质疑经济机制、选择偏差、尾部风险和数据缺口。' },
  demo_candidate: { title: '模拟盘候选', note: '仅进入模拟盘候选池，不发单。实盘需另行审批。' },
}
const cadenceNames = { realtime: '实时', '15m': '每 15 分钟收盘', '1H': '每小时', '4H': '每 4 小时', daily: '每日', weekly: '每周', monthly: '每月' }
const jobNames = {
  'watch-realtime-market-position-anomaly': '行情、持仓和异常监控',
  'closure-conditions-liquidity': '执行条件与流动性',
  'entry-risk-review': '入场条件与风险复核',
  'core-signal': '核心信号',
  'return-attribution-strategy-health': '收益归因与策略健康',
  'candidate-competition-rolling-validation': '候选竞争和滚动验证',
  'profitability-review-invalidation-audit': '盈利复核与失效审计',
}
const reasonNames = {
  cost_gate_failed: '成本闸门未通过', cost_gate_rejected: '成本闸门拒绝',
  signal_not_triggered: '信号未触发', portfolio_not_approved: '组合未批准',
  expected_net_not_positive: '成本后预期净期望 ≤ 0',
  risk_adjusted_net_not_positive: '扣除误差与尾部后安全净期望 ≤ 0',
  symbol_not_allowed: '品种不在许可范围', invalid_side: '方向无效',
  invalid_numeric_state: '数值状态无效', leverage_inconsistent: '同品杠杆不一致',
  leverage_above_policy: '杠杆超过上限', existing_invalid: '已有仓位无效',
  existing_over_budget: '已有仓位超预算', invalid_request: '请求无效',
  duplicate_instance: '实例重复', duplicate_signal: '信号重复',
  cannot_quantize_reduction: '缩减后无法量化', below_minimum_after_reduction: '缩减后低于最小量',
  budget_limit: '预算上限', insufficient_training_observations: '训练样本不足，未计算期望',
}

const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const text = value => typeof value === 'string' && value.trim().length > 0
const finite = Number.isFinite
const count = value => Number.isSafeInteger(value) && value >= 0
const positive = value => finite(value) && value > 0
const nonnegative = value => finite(value) && value >= 0
const nullableNumber = value => value === null || finite(value)
const timestamp = value => count(value) && value > 0 && Number.isFinite(new Date(value).getTime())
const hash = value => typeof value === 'string' && /^[a-f0-9]{64}$/i.test(value)
const side = value => [-1, 0, 1].includes(value)
const tradeSide = value => [-1, 1].includes(value)
const strings = value => Array.isArray(value) && value.every(text)
const exact = (value, expected) => Array.isArray(value) && value.length === expected.length &&
  expected.every((item, index) => value[index] === item)
const covers = (rows, key, expected) => Array.isArray(rows) && rows.length === expected.length &&
  expected.every(item => rows.filter(row => row?.[key] === item).length === 1)
const near = (left, right, tolerance = 1e-6) => finite(left) && finite(right) &&
  Math.abs(left - right) <= tolerance * Math.max(1, Math.abs(left), Math.abs(right))
const finiteKeys = (value, keys) => isObject(value) && keys.every(key => finite(value[key]))
const nonnegativeKeys = (value, keys) => isObject(value) && keys.every(key => nonnegative(value[key]))

function costStat(stat) {
  return finiteKeys(stat, costKeys) && count(stat.observations) && count(stat.trades) &&
    stat.trades <= stat.observations && nonnegative(stat.costBps) &&
    finite(stat.hitRate) && stat.hitRate >= 0 && stat.hitRate <= 1
}
function costPeriods(value) {
  return isObject(value) && ['all', 'train', 'test'].every(key => costStat(value[key]))
}
function icStat(value) {
  return isObject(value) && count(value.n) && finite(value.pearson) && finite(value.spearman) &&
    Math.abs(value.pearson) <= 1 && Math.abs(value.spearman) <= 1
}
function icPair(value) {
  return isObject(value) && icStat(value.train) && icStat(value.test)
}
function timeframeStat(value) {
  return finiteKeys(value, timeframeKeys) && count(value.trades) &&
    nonnegative(value.costUsdt) && nonnegative(value.maxClosedDrawdownUsdt) &&
    finite(value.hitRate) && value.hitRate >= 0 && value.hitRate <= 1
}
const scoreTotal = value => scoreKeys.reduce((sum, key) => sum + value[key], 0)
const sumCounts = value => Object.values(value).reduce((sum, item) => sum + item, 0)

function validData(d) {
  const periods = d?.periods
  const assets = d?.assets
  return d?.verifiedFrames === true && text(d.source) && hash(d.baseSha256) &&
    hash(d.framesSha256) && hash(d.framesFileSha256) && strings(d.limitations) &&
    isObject(periods) && Object.keys(periods).length === frames.length &&
    frames.every(frame => timestamp(periods[frame]?.start) && timestamp(periods[frame]?.end) &&
      periods[frame].start < periods[frame].end && positive(periods[frame].count) &&
      hash(periods[frame].sha256)) &&
    isObject(assets) && Object.keys(assets).length === symbols.length &&
    symbols.every(symbol => {
      const item = assets[symbol]
      return isObject(item) && text(item.instrument) && text(item.state) && text(item.permission) &&
        [item.unit, item.lot, item.minimum, item.tick, item.minNotional, item.spreadBps,
          item.medianQuote15m, item.weekendMedian15m].every(nonnegative) &&
        count(item.zeroVolume15m) && positive(item.funding) && typeof item.eligible === 'boolean'
    })
}

function validEconomics(e) {
  const model = e?.costModel
  return isObject(e) && e.capitalUsdt === 200 && near(e.primaryCapitalOpportunityAnnual, .05) &&
    exact(e.capitalOpportunityAnnualRatesStudied, opportunityRates) &&
    isObject(e.capitalOpportunityScenarios) &&
    exact(Object.keys(e.capitalOpportunityScenarios).sort(), [...opportunityRateKeys].sort()) &&
    finiteKeys(model, ['commissionBpsPerSide', 'spreadBpsPerSide', 'slippageBpsPerSide',
      'roundTripDirectBps', 'failureProbability', 'failureLossBps', 'capitalOpportunityAnnual']) &&
    Object.keys(model).every(key => key === 'provenance' ? text(model[key]) : nonnegative(model[key]))
}

function validScenarioSummary(value, holdingHours, evaluated) {
  return isObject(value) && positive(holdingHours) && count(evaluated) &&
    exact(Object.keys(value).sort(), [...opportunityRateKeys].sort()) &&
    opportunityRateKeys.every((key, index) => {
      const item = value[key]
      return isObject(item) && near(item.annualRate, opportunityRates[index]) &&
        item.evaluated === evaluated && count(item.passedExpectedNet) &&
        count(item.passedRiskAdjustedNet) && count(item.passedBothGates) &&
        item.passedExpectedNet <= evaluated && item.passedRiskAdjustedNet <= evaluated &&
        item.passedBothGates <= evaluated && nonnegative(item.capitalOpportunityBpsAtHoldingHours) &&
        near(item.capitalOpportunityBpsAtHoldingHours,
          item.annualRate * holdingHours / (365 * 24) * 10000)
    })
}

function validSizing(s) {
  if (!isObject(s) || s.capitalUsdt !== 200 || !positive(s.grossCapUsdt) || !text(s.formula) ||
      !exact(s.riskBudgetsUsdt, budgetScenarios) ||
      !covers(s.products, 'symbol', symbols) || typeof s.allFeasibleAtBaseRisk !== 'boolean') return false
  const products = s.products.every(product => {
    if (!isObject(product) || !text(product.instrument) || typeof product.feasible !== 'boolean' ||
        typeof product.reason !== 'string' ||
        !['atrPct14', 'baseRiskBudgetUsdt', 'capitalShare', 'contractUnit', 'contracts', 'lot',
          'lotNotionalUsdt', 'minimum', 'minimumNotionalUsdt', 'minimumRiskAtStopUsdt',
          'notionalUsdt', 'plannedRiskUsdt', 'priceAtEnd', 'roundTripCostRate',
          'roundingWasteUsdt', 'stopRate', 'tick'].every(key => nonnegative(product[key])) ||
        !positive(product.contractUnit) || !positive(product.lot) || !positive(product.minimum) ||
        !positive(product.baseRiskBudgetUsdt) || !positive(product.priceAtEnd) ||
        !positive(product.stopRate) || !positive(product.roundTripCostRate) ||
        !Array.isArray(product.riskScenarios) ||
        !exact(product.riskScenarios.map(item => item?.riskBudgetUsdt), budgetScenarios)) return false
    const scenarios = product.riskScenarios.every(item => isObject(item) &&
      typeof item.feasible === 'boolean' && typeof item.reason === 'string' &&
      ['contracts', 'notionalUsdt', 'plannedRiskUsdt', 'riskBudgetUsdt', 'roundingWasteUsdt']
        .every(key => nonnegative(item[key])) &&
      item.plannedRiskUsdt <= item.riskBudgetUsdt + 1e-7)
    const base = product.riskScenarios.find(item => near(item.riskBudgetUsdt, product.baseRiskBudgetUsdt))
    return scenarios && !!base && near(base.contracts, product.contracts) &&
      near(base.notionalUsdt, product.notionalUsdt) &&
      near(base.plannedRiskUsdt, product.plannedRiskUsdt) &&
      product.plannedRiskUsdt <= product.baseRiskBudgetUsdt + 1e-7 &&
      product.notionalUsdt <= s.grossCapUsdt + 1e-7
  })
  const summary = s.summary
  return products && s.allFeasibleAtBaseRisk === s.products.every(item => item.feasible) &&
    isObject(summary) && summary.total === 4 && summary.feasibleProducts === s.products.filter(item => item.feasible).length &&
    near(summary.largestMinimumNotionalUsdt, Math.max(...s.products.map(item => item.minimumNotionalUsdt))) &&
    near(summary.smallestMinimumNotionalUsdt, Math.min(...s.products.map(item => item.minimumNotionalUsdt)))
}

function allocationRequest(row) {
  return isObject(row) && text(row.instance) && symbols.includes(row.symbol) && tradeSide(row.side) &&
    text(row.signalId) && typeof row.allowScale === 'boolean' &&
    ['approved', 'reduced', 'rejected'].includes(row.decision) &&
    typeof row.triggered === 'boolean' && typeof row.costGatePass === 'boolean' &&
    ['contracts', 'leverage', 'notionalUsdt', 'plannedRiskUsdt', 'computedPlannedRiskUsdt',
      'holdingHours', 'lot', 'minimum', 'roundTripCostRate', 'stopRate'].every(key => nonnegative(row[key])) &&
    positive(row.lot) && positive(row.minimum) && positive(row.holdingHours) && positive(row.stopRate) &&
    finite(row.score) && near(row.computedPlannedRiskUsdt, row.plannedRiskUsdt) &&
    count(row.rank) && row.rank > 0 &&
    (row.decision === 'rejected' ? strings(row.reasons) && row.reasons.length > 0 :
      row.reasons == null || strings(row.reasons))
}

function validPortfolio(portfolio, sizing, economics) {
  const policy = portfolio?.policy
  const allocation = portfolio?.allocationResult
  const caps = portfolio?.capabilities
  return isObject(portfolio) && isObject(policy) &&
    policy.capitalUsdt === economics.capitalUsdt && policy.capitalUsdt === sizing.capitalUsdt &&
    ['correlatedRiskUsdt', 'grossUsdt', 'longUsdt', 'minimumCashBufferUsdt',
      'netUsdt', 'productRiskUsdt', 'shortUsdt', 'totalRiskUsdt', 'maxLeverage']
      .every(key => positive(policy[key])) &&
    policy.maxLeverage === 1 && policy.grossUsdt <= policy.capitalUsdt &&
    policy.minimumCashBufferUsdt <= policy.capitalUsdt &&
    policy.longUsdt + policy.shortUsdt >= policy.grossUsdt &&
    near(policy.grossUsdt, sizing.grossCapUsdt) &&
    text(portfolio.allocationScope) &&
    /offline candidate proposals only/i.test(portfolio.allocationScope) &&
    /not verified/i.test(portfolio.allocationScope) &&
    isObject(caps) && exact(Object.keys(caps).sort(), [...portfolioCapabilities].sort()) &&
    portfolioCapabilities.every(key => caps[key] === true) && isObject(allocation) &&
    ['ok', 'rejected'].includes(allocation.status) &&
    Array.isArray(allocation.decisions) && allocation.decisions.every(allocationRequest) &&
    Array.isArray(allocation.rejected) && allocation.rejected.every(allocationRequest) &&
    new Set([...allocation.decisions, ...allocation.rejected].map(item => item.instance)).size ===
      allocation.decisions.length + allocation.rejected.length &&
    isObject(allocation.leverageCheck) && allocation.leverageCheck.automatic === true &&
    typeof allocation.leverageCheck.consistent === 'boolean' &&
    positive(allocation.leverageCheck.maxLeverage) &&
    Array.isArray(allocation.leverageCheck.conflicts) &&
    allocation.leverageCheck.conflicts.every(text) &&
    (allocation.leverageCheck.byProduct == null ||
      (isObject(allocation.leverageCheck.byProduct) &&
        Object.entries(allocation.leverageCheck.byProduct).every(([symbol, value]) =>
          symbols.includes(symbol) && positive(value)))) &&
    isObject(allocation.remaining) &&
    ['cashBufferUsdt', 'grossUsdt', 'longUsdt', 'netAbsUsdt', 'shortUsdt', 'totalRiskUsdt']
      .every(key => finite(allocation.remaining[key])) &&
    isObject(allocation.remaining.productRiskBySymbol) &&
    covers(Object.entries(allocation.remaining.productRiskBySymbol).map(([symbol, value]) => ({ symbol, value })),
      'symbol', symbols) &&
    Object.values(allocation.remaining.productRiskBySymbol).every(finite) &&
    isObject(allocation.remaining.correlatedRiskByGroup) &&
    Object.values(allocation.remaining.correlatedRiskByGroup).every(finite) &&
    isObject(allocation.used) &&
    (Object.keys(allocation.used).length === 0 ||
      (['grossUsdt', 'longUsdt', 'riskUsdt', 'shortUsdt'].every(key => finite(allocation.used[key])) &&
        isObject(allocation.used.productRiskUsdt) && isObject(allocation.used.groupRiskUsdt))) &&
    Array.isArray(allocation.sameProductOppositeSides) &&
    allocation.sameProductOppositeSides.every(symbol => symbols.includes(symbol))
}

function validOpportunity(opportunity, portfolio) {
  const formula = opportunity?.formula
  const rows = opportunity?.candidates
  if (!isObject(opportunity) || !text(opportunity.decision) || !Array.isArray(rows) || !rows.length ||
      !isObject(formula) || !['correlation', 'dailyEdge', 'edgeRatio', 'expectedReturn', 'liquidity',
        'marginalRisk', 'penalties', 'reliability']
        .every(key => text(formula[key])) || !count(opportunity.rankedCount) ||
      !count(opportunity.eligibleCount) || !count(opportunity.selectedCount) ||
      !strings(opportunity.selected) || !positive(opportunity.holdingHours) ||
      !count(opportunity.existingPositionsProvided) || !text(opportunity.correlationBasis)) return false
  const validCandidates = rows.every((row, index) => isObject(row) && row.rank === index + 1 &&
    text(row.instance) && text(row.signalId) && symbols.includes(row.symbol) && tradeSide(row.side) &&
    side(row.current4HSide) && typeof row.triggered === 'boolean' &&
    typeof row.gatePass === 'boolean' && typeof row.eligible === 'boolean' &&
    row.eligible === (row.triggered && row.gatePass) && text(row.reason) &&
    row.expectedReturnSignal === 'opportunitySide' && row.holdingHours === opportunity.holdingHours &&
    ['contracts', 'notionalUsdt', 'plannedRiskUsdt', 'potentialLossUsdt',
      'marginalRiskUsdt', 'spreadCostUsdt', 'roundTripCostRate', 'stopRate'].every(key => nonnegative(row[key])) &&
    positive(row.notionalUsdt) && positive(row.potentialLossUsdt) && positive(row.stopRate) &&
    ['correlation', 'correlationMaxAbs', 'marketCorrelationContext', 'liquidity', 'reliability',
      'score', 'tailReserveBps', 'uncertaintyBps'].every(key => finite(row[key])) &&
    count(row.trainingObservations) &&
    row.correlation >= -1 && row.correlation <= 1 && row.correlationMaxAbs >= 0 &&
    row.correlationMaxAbs <= 1 && row.correlationMaxAbs >= Math.abs(row.correlation) &&
    row.marketCorrelationContext >= -1 && row.marketCorrelationContext <= 1 &&
    isObject(row.correlationComparison) &&
    typeof row.correlationComparison.available === 'boolean' &&
    row.correlationComparison.candidateHoldingHours === row.holdingHours &&
    nonnegative(row.correlationComparison.maxAbs) && row.correlationComparison.maxAbs <= 1 &&
    finite(row.correlationComparison.value) && Math.abs(row.correlationComparison.value) <= 1 &&
    Array.isArray(row.correlationComparison.peers) && text(row.correlationComparison.reason) &&
    near(row.correlationComparison.maxAbs, row.correlationMaxAbs) &&
    near(row.correlationComparison.value, row.correlation) &&
    (opportunity.existingPositionsProvided !== 0 ||
      (row.correlationComparison.available === true && row.correlation === 0 &&
        row.correlationMaxAbs === 0 && row.correlationComparison.peers.length === 0 &&
        row.correlationComparison.reason === 'no_existing_positions_provided')) &&
    row.liquidity >= 0 && row.liquidity <= 1 &&
    row.reliability >= 0 && row.reliability <= 1 && row.holdingHours > 0 &&
    near(row.potentialLossUsdt, row.plannedRiskUsdt) &&
    near(row.marginalRiskUsdt, row.plannedRiskUsdt * (1 + .25 * Math.max(0, row.correlation))) &&
    finiteKeys(row.scoreComponents, scoreKeys) &&
    near(scoreTotal(row.scoreComponents), row.score, 1e-5) &&
    (row.expectedNetBps === null
      ? row.expectedGrossBps === null && row.riskAdjustedNetBps === null &&
        row.riskAdjustedNetUsdt === null && row.expectedNetUsdt === 0 &&
        row.triggered === false && row.gatePass === false && row.eligible === false &&
        row.tailReserveBps === 0 && row.uncertaintyBps === 0 &&
        row.scoreComponents.dailyEdge === 0 && row.scoreComponents.edgeRatio === 0
      : finite(row.expectedGrossBps) && finite(row.expectedNetBps) && finite(row.expectedNetUsdt) &&
        finite(row.riskAdjustedNetBps) && finite(row.riskAdjustedNetUsdt) &&
        near(row.riskAdjustedNetBps, row.expectedNetBps - row.uncertaintyBps - row.tailReserveBps) &&
        near(row.expectedNetUsdt, row.expectedNetBps * row.notionalUsdt / 10000) &&
        near(row.riskAdjustedNetUsdt, row.riskAdjustedNetBps * row.notionalUsdt / 10000)))
  const eligible = rows.filter(row => row.eligible)
  const selected = eligible.filter(row => opportunity.selected.includes(row.instance))
  const allocationMap = new Map([
    ...portfolio.allocationResult.decisions,
    ...portfolio.allocationResult.rejected,
  ].map(item => [item.instance, item]))
  const matchesAllocation = rows.every(row => {
    const allocation = allocationMap.get(row.instance)
    return !!allocation && allocation.symbol === row.symbol && allocation.side === row.side &&
      allocation.costGatePass === row.gatePass && allocation.triggered === row.triggered &&
      allocation.notionalUsdt === row.notionalUsdt && allocation.plannedRiskUsdt === row.plannedRiskUsdt &&
      near(allocation.computedPlannedRiskUsdt, row.plannedRiskUsdt) &&
      near(allocation.score, row.score)
  })
  return validCandidates && matchesAllocation && opportunity.rankedCount === rows.length &&
    opportunity.eligibleCount === eligible.length &&
    opportunity.selectedCount === selected.length &&
    new Set(opportunity.selected).size === opportunity.selected.length &&
    opportunity.selected.every(id => eligible.some(row => row.instance === id))
}

function validFunding(funding) {
  const rows = funding?.products
  const summary = funding?.summary
  return isObject(funding) && exact(funding.lookbacksDays, [7, 28]) &&
    text(funding.factorDirection) && text(funding.signalTiming) && text(funding.target) &&
    isObject(rows) && covers(Object.entries(rows).map(([symbol, value]) => ({ symbol, value })), 'symbol', symbols) &&
    Object.entries(rows).every(([symbol, product]) => {
      if (!isObject(product) || product.symbol !== symbol || !costPeriods(product.baselinePriceTrend) ||
          !isObject(product.comparison) || !text(product.comparison.betterOnTest) ||
          !finite(product.comparison.incremental28Minus7TestUsdt) ||
          !finite(product.comparison.incremental28Minus7TrainUsdt)) return false
      return ['lookback7d', 'lookback28d'].every(key => {
        const item = product[key]
        return isObject(item) && text(item.factorId) && text(item.verdict) &&
          Object.hasOwn(gradeNames, item.status) && costPeriods(item.standalone) &&
          costPeriods(item.combinedWithPriceTrend) && icPair(item.ic) &&
          finiteKeys(item.incrementalOverBaseline, ['all', 'test', 'train'])
      })
    }) &&
    isObject(summary) && summary.promotion === false &&
    Array.isArray(summary.supported7d) && summary.supported7d.every(symbol => symbols.includes(symbol)) &&
    Array.isArray(summary.supported28d) && summary.supported28d.every(symbol => symbols.includes(symbol)) &&
    new Set(summary.supported7d).size === summary.supported7d.length &&
    new Set(summary.supported28d).size === summary.supported28d.length
}

function roleAvailable(value) {
  return isObject(value) && typeof value.available === 'boolean'
}

function validTimeframes(timeframes, summary) {
  const roles = timeframes?.latestRoles
  const variants = timeframes?.variants
  const verdicts = timeframes?.roleVerdicts
  const definitions = timeframes?.roleDefinitions
  const expectedVariants = ['baseline4h', 'plusWeekly', 'plusDaily', 'plusHourly', 'full',
    'ablateWeekly', 'ablateDaily', 'ablateHourly', 'ablateLiquidity']
  const validLatest = isObject(roles) && covers(
    Object.entries(roles).map(([symbol, value]) => ({ symbol, value })), 'symbol', symbols) &&
    Object.entries(roles).every(([symbol, item]) => {
      const weekly = item?.weekly
      const daily = item?.daily
      const hourly = item?.hourly
      const liquidity = item?.liquidity15m
      const opportunity = item?.opportunity4H
      return isObject(item) && timestamp(item.asOf) &&
        roleAvailable(weekly) && count(weekly.bars) && finite(weekly.return) && side(weekly.side) &&
        roleAvailable(daily) && count(daily.bars) && finite(daily.atrPct14) && finite(daily.drawdown20) &&
        text(daily.level) && finite(daily.riskScale) && finite(daily.volLong20) &&
        finite(daily.volShort5) && finite(daily.volRatio) &&
        roleAvailable(hourly) && typeof hourly.confirmed === 'boolean' &&
        finite(hourly.return12h) && side(hourly.side) &&
        roleAvailable(liquidity) && ['baselineMeanQuoteVolume', 'latestQuoteVolume', 'ratio',
          'recentMeanQuoteVolume'].every(key => finite(liquidity[key]) && liquidity[key] >= 0) &&
        typeof liquidity.liquid === 'boolean' && finite(liquidity.score) &&
        isObject(opportunity) && side(opportunity.action) && side(opportunity.side) &&
        finite(opportunity.breakout) && finite(opportunity.trend) && finite(opportunity.correlation) &&
        symbols.includes(symbol)
    })
  const validVariants = Array.isArray(variants) && covers(variants, 'key', expectedVariants) &&
    variants.every(item => isObject(item) && text(item.key) && text(item.name) &&
      isObject(item.gates) && Object.keys(gateNames).every(key => typeof item.gates[key] === 'boolean') &&
      ['all', 'train', 'test'].every(key => timeframeStat(item[key])) &&
      finiteKeys(item.differenceVsBaseline, ['allNetUsdt', 'testNetUsdt', 'testTrades', 'trainNetUsdt']) &&
      isObject(item.rejections) && Object.values(item.rejections).every(count))
  const variantMap = new Map(Array.isArray(variants) ? variants.map(item => [item?.key, item]) : [])
  const full = variantMap.get('full')
  const validVerdicts = Array.isArray(verdicts) && verdicts.length === 4 &&
    covers(verdicts, 'role', ['weekly', 'daily', 'hourly', 'liquidity']) &&
    verdicts.every(item => isObject(item) && text(item.label) && text(item.status) &&
      text(item.comparisonBasis) && item.treatment === 'full' &&
      item.control === roleControls[item.role] && item.statisticalSignificanceClaimed === false &&
      typeof item.supportedInBothPeriods === 'boolean' &&
      finite(item.trainDeltaUsdt) && finite(item.testDeltaUsdt) &&
      (item.supportedInBothPeriods === (item.trainDeltaUsdt > 0 && item.testDeltaUsdt > 0)) &&
      isObject(full) && isObject(variantMap.get(item.control)) &&
      near(item.trainDeltaUsdt, full.train.netUsdt - variantMap.get(item.control).train.netUsdt) &&
      near(item.testDeltaUsdt, full.test.netUsdt - variantMap.get(item.control).test.netUsdt))
  const best = summary?.bestTimeframeVariantOnTest
  const variant = Array.isArray(variants) ? variants.find(item => item.key === best?.key) : undefined
  return isObject(timeframes) && text(timeframes.conclusion) &&
    text(timeframes.marginalContributionBasis) && validLatest && validVariants &&
    validVerdicts && isObject(definitions) && ['15m', '1H', '4H', '1D', '1W']
      .every(key => text(definitions[key])) &&
    isObject(best) && !!variant && best.name === variant.name &&
    near(best.trainNetUsdt, variant.train.netUsdt) &&
    near(best.testNetUsdt, variant.test.netUsdt) &&
    best.trainTrades === variant.train.trades && best.testTrades === variant.test.trades &&
    best.stillNegative === (best.testNetUsdt <= 0) &&
    best.positiveInBothPeriods === (best.trainNetUsdt > 0 && best.testNetUsdt > 0)
}

function costGateComponent(value) {
  return finiteKeys(value, ['capitalOpportunity', 'commission', 'failure', 'funding', 'slippage',
    'spread', 'tailReserve', 'uncertainty']) &&
    value.commission <= 0 && value.spread <= 0 && value.slippage <= 0 &&
    value.uncertainty <= 0 && value.tailReserve <= 0
}

function evaluationScenario(value, annualRate, holdingHours, policy) {
  if (!isObject(value) || typeof value.pass !== 'boolean' || !strings(value.reasons) ||
      !nonnegative(value.capitalOpportunityBps) || !nullableNumber(value.expectedNetBps) ||
      !nullableNumber(value.riskAdjustedNetBps) ||
      !near(value.capitalOpportunityBps, annualRate * holdingHours / (365 * 24) * 10000)) return false
  const expectedReasons = value.expectedNetBps === null
    ? ['insufficient_training_observations']
    : [
        ...(value.expectedNetBps <= policy.minimumPassingNetBps ? ['expected_net_not_positive'] : []),
        ...(value.riskAdjustedNetBps !== null && value.riskAdjustedNetBps <= policy.minimumPassingNetBps
          ? ['risk_adjusted_net_not_positive'] : []),
      ]
  return exact(value.reasons, expectedReasons) && value.pass === (expectedReasons.length === 0) &&
    (value.expectedNetBps === null
      ? value.riskAdjustedNetBps === null
      : finite(value.riskAdjustedNetBps))
}

function validCostGate(gate, opportunity) {
  const policy = gate?.policy
  const summary = gate?.summary
  const evaluations = gate?.evaluations
  const rows = opportunity.candidates
  const holdingHours = opportunity.holdingHours
  if (!isObject(gate) || !text(gate.formula) || !isObject(policy) ||
      !nonnegativeKeys(policy, ['capitalOpportunityAnnual', 'commissionBpsPerSide',
        'failureLossBps', 'failureProbability', 'minimumPassingNetBps', 'perSideDirectRate',
        'roundTripDirectBps', 'roundTripDirectRate', 'slippageBpsPerSide', 'spreadBpsPerSide']) ||
      !exact(gate.capitalOpportunityRates, opportunityRates) ||
      !validScenarioSummary(gate.capitalOpportunityScenarios, holdingHours, rows.length) ||
      !Array.isArray(evaluations) || evaluations.length !== rows.length ||
      !isObject(summary) || !text(summary.decision)) return false
  const validRows = evaluations.every((item, index) => {
    const candidate = rows[index]
    const components = item?.componentsBps
    const itemScenarios = item?.capitalOpportunityScenarios
    const insufficient = item?.expectedNetBps === null
    const scenarioValid = isObject(itemScenarios) &&
      exact(Object.keys(itemScenarios).sort(), [...opportunityRateKeys].sort()) &&
      opportunityRateKeys.every((key, position) =>
        evaluationScenario(itemScenarios[key], opportunityRates[position], holdingHours, policy))
    if (!isObject(item) || !scenarioValid || item.rank !== candidate.rank ||
        item.instance !== candidate.instance ||
        item.symbol !== candidate.symbol || item.side !== candidate.side ||
        item.triggered !== candidate.triggered || item.pass !== candidate.gatePass ||
        typeof item.pass !== 'boolean' || !strings(item.reasons) ||
        !nonnegative(item.tailReserveBps) || !nonnegative(item.uncertaintyBps)) return false
    const fivePercent = itemScenarios['5%']
    const expectedReasons = insufficient
      ? ['insufficient_training_observations']
      : [
          ...(item.expectedNetBps <= policy.minimumPassingNetBps ? ['expected_net_not_positive'] : []),
          ...(item.riskAdjustedNetBps !== null && item.riskAdjustedNetBps <= policy.minimumPassingNetBps
            ? ['risk_adjusted_net_not_positive'] : []),
        ]
    const sameNullable = (left, right) => left === null ? right === null : right !== null && near(left, right)
    if (!exact(item.reasons, expectedReasons) || item.pass !== (expectedReasons.length === 0) ||
        !sameNullable(item.expectedNetBps, fivePercent.expectedNetBps) ||
        !sameNullable(item.riskAdjustedNetBps, fivePercent.riskAdjustedNetBps) ||
        item.pass !== fivePercent.pass || !exact(item.reasons, fivePercent.reasons)) return false
    if (insufficient) {
      return item.componentsBps === null && item.grossReturnBps === null &&
        item.expectedNetUsdt === null && item.riskAdjustedNetUsdt === null &&
        item.tailReserveBps === 0 && item.uncertaintyBps === 0 &&
        candidate.expectedNetBps === null && candidate.riskAdjustedNetBps === null &&
        candidate.expectedNetUsdt === 0 && candidate.riskAdjustedNetUsdt === null
    }
    if (!costGateComponent(components) || !finite(item.grossReturnBps) ||
        !finite(item.expectedNetBps) || !finite(item.riskAdjustedNetBps) ||
        !finite(item.expectedNetUsdt) || !finite(item.riskAdjustedNetUsdt)) return false
    const fixedCosts = components.commission + components.spread + components.slippage +
      components.funding + components.failure
    const scenariosMatch = opportunityRateKeys.every((key, position) => {
      const scenario = itemScenarios[key]
      return near(scenario.expectedNetBps,
          item.grossReturnBps + fixedCosts - scenario.capitalOpportunityBps) &&
        near(scenario.riskAdjustedNetBps,
          scenario.expectedNetBps - item.uncertaintyBps - item.tailReserveBps)
    })
    return scenariosMatch && near(components.capitalOpportunity, -fivePercent.capitalOpportunityBps) &&
      near(components.uncertainty, -item.uncertaintyBps) &&
      near(components.tailReserve, -item.tailReserveBps) &&
      near(item.expectedNetBps, item.grossReturnBps + fixedCosts + components.capitalOpportunity) &&
      near(item.riskAdjustedNetBps, item.expectedNetBps - item.uncertaintyBps - item.tailReserveBps) &&
      near(item.grossReturnBps, candidate.expectedGrossBps) &&
      sameNullable(item.expectedNetBps, candidate.expectedNetBps) &&
      sameNullable(item.riskAdjustedNetBps, candidate.riskAdjustedNetBps) &&
      near(item.expectedNetUsdt, candidate.expectedNetUsdt) &&
      sameNullable(item.riskAdjustedNetUsdt, candidate.riskAdjustedNetUsdt)
  })
  const passExpected = evaluations.filter(item => item.expectedNetBps !== null &&
    !item.reasons.includes('expected_net_not_positive')).length
  const passRisk = evaluations.filter(item => item.riskAdjustedNetBps !== null &&
    !item.reasons.includes('risk_adjusted_net_not_positive')).length
  const passBoth = evaluations.filter(item => item.pass).length
  const scenarioSummaryMatches = opportunityRateKeys.every(key => {
    const values = evaluations.map(item => item.capitalOpportunityScenarios[key])
    const item = gate.capitalOpportunityScenarios[key]
    return item.evaluated === values.length &&
      item.passedExpectedNet === values.filter(value => value.expectedNetBps !== null &&
        !value.reasons.includes('expected_net_not_positive')).length &&
      item.passedRiskAdjustedNet === values.filter(value => value.riskAdjustedNetBps !== null &&
        !value.reasons.includes('risk_adjusted_net_not_positive')).length &&
      item.passedBothGates === values.filter(value => value.pass).length
  })
  return validRows && scenarioSummaryMatches && count(summary.evaluated) &&
    summary.evaluated === rows.length && count(summary.passedBothGates) &&
    summary.passedBothGates === passBoth && count(summary.passedExpectedNet) &&
    summary.passedExpectedNet === passExpected && count(summary.passedRiskAdjustedNet) &&
    summary.passedRiskAdjustedNet === passRisk
}

function factorCorrelation(value) {
  return isObject(value) && finite(value.maxAbs) && value.maxAbs >= 0 && value.maxAbs <= 1 &&
    Array.isArray(value.strongest) && value.strongest.length > 0 &&
    value.strongest.every(item => isObject(item) && text(item.id) && finite(item.spearman) &&
      Math.abs(item.spearman) <= 1) &&
    near(value.maxAbs, Math.max(...value.strongest.map(item => Math.abs(item.spearman))))
}

function factorDecay(value, available) {
  if (!available) return value === null
  return isObject(value) && text(value.basis) && nullableNumber(value.halfLifeBars) &&
    (value.halfLifeBars === null || value.halfLifeBars >= 0) &&
    Array.isArray(value.horizonBars) && value.horizonBars.length > 0 &&
    value.horizonBars.every(item => Number.isSafeInteger(item) && item > 0) &&
    isObject(value.trainIC) &&
    exact(Object.keys(value.trainIC).sort(), value.horizonBars.map(String).sort()) &&
    Object.values(value.trainIC).every(icStat) && count(value.sameSignThroughBars)
}

function pValueResult(value, alpha) {
  return isObject(value) && finiteKeys(value, ['holmAdjustedPValue', 'rawPValue']) &&
    value.rawPValue >= 0 && value.rawPValue <= 1 && value.holmAdjustedPValue >= value.rawPValue &&
    value.holmAdjustedPValue <= 1 && typeof value.significant === 'boolean' &&
    value.significant === (value.holmAdjustedPValue <= alpha)
}

function validMultipleTesting(value, familySize, tested, unavailable, alpha) {
  return isObject(value) && near(value.alpha, alpha) && value.familySize === familySize &&
    text(value.method) && value.testedHypotheses === tested &&
    value.unavailableHypotheses === unavailable &&
    pValueResult(value.train, alpha) && pValueResult(value.test, alpha) &&
    typeof value.significantInBothAfterHolm === 'boolean' &&
    value.significantInBothAfterHolm === (value.train.significant && value.test.significant)
}

function validFactors(factors, summary) {
  const rows = factors?.factors
  if (!isObject(factors) || factors.fixedBeforeEvaluation !== true ||
      factors.fixedBaselineRetained !== true ||
      factors.adaptiveSearchUsed !== false || !text(factors.searchProtocol) ||
      !text(factors.correlationBasis) || !text(factors.costContributionBasis) ||
      factors.holidayCalendarAuthoritative !== false || factors.holidayDataStatus !== 'X' ||
      !text(factors.holidayTreatment) ||
      !count(factors.hypothesisCount) || !count(factors.hypothesisLimit) ||
      factors.hypothesisCount > factors.hypothesisLimit ||
      factors.registeredTrialCount !== factors.hypothesisCount ||
      factors.trialCount !== factors.availableCount ||
      !Array.isArray(rows) || !rows.length || rows.length !== factors.hypothesisCount ||
      new Set(rows.map(item => item?.id)).size !== rows.length) return false
  const familySize = rows.length
  const available = rows.filter(item => item.available)
  const missing = rows.filter(item => !item.available)
  const alpha = factors.multiplicity?.alpha
  if (!finite(alpha) || alpha <= 0 || alpha >= 1) return false
  const validRows = rows.every(item => isObject(item) && text(item.id) && text(item.name) &&
    text(item.category) && Object.hasOwn(gradeNames, item.grade) && item.status === item.grade &&
    item.fixedHypothesis === true &&
    text(item.mechanism) && text(item.formula) && text(item.source) &&
    strings(item.requiredData) && item.requiredData.length > 0 &&
    Array.isArray(item.applicability) && item.applicability.length > 0 &&
    item.applicability.every(symbol => symbols.includes(symbol)) &&
    typeof item.missingReason === 'string' && count(item.missingRows) &&
    typeof item.available === 'boolean' &&
    (item.available
      ? icPair(item.ic) && costPeriods(item.costContribution) && factorDecay(item.decay, true) &&
        factorCorrelation(item.correlation) && item.grade !== 'X' &&
        item.missingReason === '' && item.missingRows === 0 &&
        validMultipleTesting(item.multipleTesting, familySize, available.length, missing.length, alpha) &&
        (item.id !== 'us_session_effect' ||
          (item.holidayCalendarAuthoritative === false && item.holidayDataStatus === 'X' &&
            text(item.holidayTreatment) &&
            item.requiredData.some(value => /holiday calendar/i.test(value))))
      : item.ic?.train === null && item.ic?.test === null && item.costContribution === null &&
        factorDecay(item.decay, false) && item.correlation === null && item.grade === 'X' &&
        item.missingReason.trim().length > 0 && item.missingRows > 0 &&
        item.multipleTesting === null))
  const categories = Object.entries(factors.gradeCounts ?? {})
  const validGrades = isObject(factors.gradeCounts) &&
    categories.every(([grade, value]) => Object.hasOwn(gradeNames, grade) && count(value)) &&
    sumCounts(factors.gradeCounts) === rows.length &&
    Object.keys(gradeNames).every(grade =>
      (factors.gradeCounts[grade] ?? 0) === rows.filter(item => item.grade === grade).length)
  const missingIds = Array.isArray(factors.missingData) ? factors.missingData : []
  const availableIds = available.map(item => item.id)
  const expectedPairs = []
  for (let left = 0; left < availableIds.length; left += 1) {
    for (let right = left + 1; right < availableIds.length; right += 1) {
      expectedPairs.push(`${availableIds[left]}|${availableIds[right]}`)
    }
  }
  const correlationsValid = isObject(factors.correlations) &&
    exact(Object.keys(factors.correlations).sort(), expectedPairs.sort()) &&
    Object.values(factors.correlations).every(result => finite(result) && Math.abs(result) <= 1) &&
    available.every(item => isObject(item.correlation) && Array.isArray(item.correlation.strongest) &&
      item.correlation.strongest.every(other => availableIds.includes(other.id)))
  const heldOut = item => validMultipleTesting(item.multipleTesting, familySize,
    available.length, missing.length, alpha) ? {
    train: item.multipleTesting.train.significant,
    test: item.multipleTesting.test.significant,
    both: item.multipleTesting.significantInBothAfterHolm,
  } : null
  const trainSignificant = available.filter(item => heldOut(item)?.train).map(item => item.id).sort()
  const testSignificant = available.filter(item => heldOut(item)?.test).map(item => item.id).sort()
  const bothSignificant = available.filter(item => heldOut(item)?.both).map(item => item.id).sort()
  const multiplicity = factors.multiplicity
  const budget = factors.searchBudget
  const multiplicityValid = isObject(multiplicity) && near(multiplicity.alpha, alpha) &&
    multiplicity.familySize === familySize && text(multiplicity.method) &&
    text(multiplicity.note) && multiplicity.testedCount === available.length &&
    multiplicity.unavailableCount === missing.length &&
    exact(multiplicity.testedPeriods, ['train', 'test']) &&
    strings(multiplicity.trainSignificant) && strings(multiplicity.testSignificant) &&
    strings(multiplicity.significantInBothPeriods) &&
    exact([...multiplicity.trainSignificant].sort(), trainSignificant) &&
    exact([...multiplicity.testSignificant].sort(), testSignificant) &&
    exact([...multiplicity.significantInBothPeriods].sort(), bothSignificant) &&
    isObject(budget) && budget.evaluatedHypotheses === available.length &&
    budget.fixedBaselineRetained === true && budget.maxHypotheses === familySize &&
    budget.registeredHypotheses === familySize && budget.remainingAdaptiveHypotheses === 0 &&
    budget.trialCount === available.length && budget.trialsPerHypothesis === 1 &&
    budget.unavailableHypotheses === missing.length
  return validRows && correlationsValid && multiplicityValid &&
    factors.availableCount === available.length && factors.missingCount === missing.length &&
    missingIds.length === missing.length && new Set(missingIds).size === missingIds.length &&
    missing.every(item => missingIds.includes(item.id)) && validGrades &&
    Array.isArray(summary.factorMissingData) &&
    JSON.stringify(summary.factorGrades) === JSON.stringify(factors.gradeCounts) &&
    exact([...summary.factorMissingData].sort(), [...factors.missingData].sort())
}

function validCross(cross, summary) {
  const gold = cross?.goldRiskCorrelation
  const lead = cross?.leadLag
  const relative = cross?.qqqSpyRelativeStrength
  const open = cross?.usOpenBtcVolatility
  const weekend = cross?.weekendActivity
  const unavailable = cross?.unavailable
  const leadRow = item => isObject(item) && text(item.direction) && text(item.frame) && text(item.label) &&
    text(item.selectionBasis) &&
    count(item.bestTrainLagBars) && item.bestTrainLagBars > 0 &&
    Array.isArray(item.lags) && item.lags.length > 0 &&
    item.lags.every(lag => isObject(lag) && count(lag.lagBars) && lag.lagBars > 0 &&
      count(lag.lagMinutes) && lag.lagMinutes > 0 && icPair(lag)) &&
    typeof item.testSameSignAsTrain === 'boolean' && finite(item.trainBestIC) &&
    finite(item.testAtBestLagIC) &&
    item.lags.some(lag => lag.lagBars === item.bestTrainLagBars &&
      near(lag.train.spearman, item.trainBestIC) &&
      near(lag.test.spearman, item.testAtBestLagIC)) &&
    item.lags.every(lag =>
      Math.abs(lag.train.spearman) <= Math.abs(item.trainBestIC) + 1e-12) &&
    item.testSameSignAsTrain ===
      ((item.trainBestIC >= 0) === (item.testAtBestLagIC >= 0))
  const ratioStat = value => isObject(value) && finiteKeys(value, ['costBps', 'grossBps', 'netBps',
    'netUsdtAt70PerLeg']) && count(value.observations) && count(value.trades) &&
    value.trades <= value.observations && nonnegative(value.costBps)
  const bucket = value => isObject(value) && count(value.n) && value.n > 0 &&
    ['meanAbsBps', 'medianAbsBps', 'p90AbsBps', 'stdevBps'].every(key => nonnegative(value[key]))
  const quoteBucket = value => isObject(value) && count(value.bars) && value.bars > 0 &&
    nonnegative(value.meanQuoteVolume) && nonnegative(value.medianQuoteVolume)
  const openValid = isObject(open) && open.descriptiveOnly === true && open.dstHandled === true &&
    text(open.frame) && text(open.openWindowEastern) && open.openWindowEastern.includes('09:30-16:00') &&
    text(open.openWindowUtc) && text(open.timezoneBasis) && /US Eastern/i.test(open.timezoneBasis) &&
    text(open.sessionTimezoneWarning) && open.symbol === 'BTC' &&
    open.holidayCalendarAuthoritative === false && open.holidayDataStatus === 'X' &&
    text(open.holidayTreatment) && count(open.missingHolidayBars) && open.missingHolidayBars > 0 &&
    strings(open.missingHolidayDates) && open.missingHolidayDates.length > 0 &&
    isObject(open.buckets) &&
    ['open', 'other'].every(key => bucket(open.buckets[key]?.train) && bucket(open.buckets[key]?.test)) &&
    isObject(open.ratios) && ['train', 'test'].every(period =>
      positive(open.ratios[period]?.meanRatio) && positive(open.ratios[period]?.medianRatio) &&
      positive(open.ratios[period]?.stdevRatio)) &&
    typeof open.consistentHigherOpenVolatility === 'boolean' &&
    open.consistentHigherOpenVolatility === ['train', 'test'].every(period =>
      open.ratios[period].meanRatio > 1 && open.ratios[period].medianRatio > 1)
  const weekendValid = isObject(weekend) && covers(
    Object.entries(weekend).map(([symbol, value]) => ({ symbol, value })), 'symbol', symbols) &&
    Object.values(weekend).every(item => isObject(item) && text(item.timezone) &&
      isObject(item.buckets) && quoteBucket(item.buckets.weekday?.train) &&
      quoteBucket(item.buckets.weekday?.test) && quoteBucket(item.buckets.weekend?.train) &&
      quoteBucket(item.buckets.weekend?.test) &&
      finite(item.medianRatioWeekendToWeekday?.train) &&
      finite(item.medianRatioWeekendToWeekday?.test) &&
      count(item.zeroVolumeBars?.weekday) && count(item.zeroVolumeBars?.weekend))
  const validUnavailable = Array.isArray(unavailable) && unavailable.length > 0 &&
    unavailable.every(item => isObject(item) && text(item.id) && text(item.reason) &&
      strings(item.requiredData) && item.status === 'X') &&
    new Set(unavailable.map(item => item.id)).size === unavailable.length
  return isObject(cross) && isObject(gold) && gold.descriptiveOnly === true &&
    text(gold.frame) && text(gold.stateRule) && Array.isArray(gold.riskAssetBasket) &&
    gold.riskAssetBasket.every(symbol => symbols.includes(symbol)) &&
    icPair(gold.states?.riskOn) && icPair(gold.states?.riskOff) &&
    isObject(lead) && lead.descriptiveOnly === true &&
    leadRow(lead.btcLeadsQqq) && leadRow(lead.qqqLeadsBtc) &&
    isObject(relative) && relative.descriptiveOnly === true && text(relative.factor) &&
    text(relative.target) && text(relative.frame) && text(relative.sampling) && icPair(relative.ic) &&
    icPair(relative.returnCorrelation) &&
    ratioStat(relative.performanceAt70UsdtPerLeg?.train) &&
    ratioStat(relative.performanceAt70UsdtPerLeg?.test) &&
    openValid && weekendValid && validUnavailable &&
    Array.isArray(summary.crossMarketUnavailable) &&
    exact([...summary.crossMarketUnavailable].sort(),
      unavailable.map(item => item.id).sort())
}

function validDeterministic(aiResearch, deterministic, opportunity, gate, allocation) {
  const checks = deterministic?.checks
  const decisions = deterministic?.decisions
  const rows = opportunity.candidates
  const aiStages = ['ai_proposal', 'rule_check', 'isolated_replay', 'independent_oos',
    'adversarial_audit', 'demo_candidate']
  const aiPipeline = aiResearch?.pipeline
  const standardChecks = ['allowedUniverseOnly', 'budgetInvariant', 'costGateRequired',
    'duplicateSignalGuard', 'leverageInvariant', 'offlineExecutionIsolation',
    'oppositeSideAllowedWithinSharedRisk']
  if (!isObject(aiResearch) || aiResearch.item !== 'Q31' ||
      aiResearch.mode !== 'scaffold_contract_only' ||
      aiResearch.status !== 'scaffold_contract_only' ||
      aiResearch.upstreamOpsStatus !== 'scaffold_contract_only' ||
      aiResearch.available !== false || aiResearch.providerConfigured !== false ||
      aiResearch.proposalPipelineContractPresent !== true ||
      aiResearch.proposalPipelineAvailable !== false ||
      aiResearch.proposalPipelineAssessment !== 'scaffold_contract_only_no_execution_evidence' ||
      aiResearch.executionEvidence !== false || !Array.isArray(aiResearch.proposals) ||
      aiResearch.proposals.length !== 0 || aiResearch.calls !== 0 ||
      aiResearch.advisoryOnly !== true || aiResearch.advisoryCannotMutateDecision !== true ||
      !text(aiResearch.status) || !text(aiResearch.source) || !text(aiResearch.note) ||
      !isObject(aiPipeline) || !exact(aiPipeline.stages, aiStages) ||
      aiPipeline.stageCount !== aiStages.length ||
      aiPipeline.promotionTarget !== 'demo_candidate_only' ||
      aiPipeline.realTradePromotion !== false || aiPipeline.aiCanExecuteCode !== false ||
      aiPipeline.aiCanChangeRiskOrPermissions !== false || aiPipeline.failureRecorded !== true ||
      aiPipeline.skippedStagePolicy !== 'reject' || aiPipeline.outOfOrderStagePolicy !== 'reject' ||
      !text(aiPipeline.proposalSchemaVersion) || !text(aiPipeline.resultSchemaVersion) ||
      aiResearch.canExecute !== false || aiResearch.canModifyRisk !== false ||
      aiResearch.canApproveLive !== false || !text(aiResearch.note) ||
      !isObject(deterministic) || !text(deterministic.actualDecision) ||
      deterministic.accountPositionsVerified !== false ||
      deterministic.offlineRecommendation !== 'no_new_positions' ||
      !text(deterministic.statementEn) ||
      !text(deterministic.helper) || deterministic.aiRequired !== false ||
      deterministic.aiCanOverride !== false || deterministic.failClosed !== true ||
      !isObject(checks) || !exact(Object.keys(checks).sort(), [...standardChecks].sort()) ||
      !standardChecks.every(key => checks[key] === true) ||
      !Array.isArray(decisions) || decisions.length !== rows.length ||
      !isObject(deterministic.decisionCounts)) return false
  const allocationMap = new Map([
    ...allocation.decisions,
    ...allocation.rejected,
  ].map(item => [item.instance, item]))
  const validDecisions = decisions.every((item, index) => {
    const candidate = rows[index]
    const allocationItem = allocationMap.get(item?.instance)
    return isObject(item) && text(item.instance) && text(item.symbol) && tradeSide(item.side) &&
      ['approve', 'reduce', 'reject'].includes(item.action) &&
      typeof item.approved === 'boolean' &&
      item.approved === (item.action !== 'reject') && strings(item.reasons) &&
      item.instance === candidate.instance && item.symbol === candidate.symbol &&
      item.side === candidate.side &&
      (item.action === 'reject'
        ? item.reasons.length > 0
        : candidate.gatePass && candidate.triggered &&
          ['approved', 'reduced'].includes(allocationItem?.decision))
  })
  const actualCounts = {
    approve: decisions.filter(item => item.action === 'approve').length,
    reduce: decisions.filter(item => item.action === 'reduce').length,
    reject: decisions.filter(item => item.action === 'reject').length,
  }
  return validDecisions && ['approve', 'reduce', 'reject'].every(key =>
    count(deterministic.decisionCounts[key]) &&
    deterministic.decisionCounts[key] === actualCounts[key])
}

function validOpsEconomics(economics, usageSummary) {
  const empty = economics?.emptyExample
  return isObject(economics) && economics.schemaVersion === 'v12.round3.economics.v1' &&
    text(economics.entrypoint) &&
    exact(economics.tiers, ['tradingNetUsdt', 'afterCapitalCostUsdt', 'afterOperatingCostsUsdt']) &&
    text(economics.capitalOpportunityFormula) && text(economics.operatingCostFormula) &&
    /substituted.*serverCostUsd/i.test(economics.serverAllocationUnknownPolicy) &&
    isObject(empty) && empty.schemaVersion === 'v12.round3.economics.v1' &&
    empty.currency === 'USD' && empty.tradingNetUsdt === null &&
    empty.capitalOpportunityCostUsdt === null && empty.afterCapitalCostUsdt === null &&
    empty.serverAllocationUsd === null && empty.serverCostUsd === null &&
    empty.afterOperatingCostsUsdt === null && empty.projectEconomicReturnUsdt === null &&
    empty.aiEstimatedCostUsd === usageSummary.estimatedCostUsd &&
    isObject(empty.tiers) &&
    exact(Object.keys(empty.tiers).sort(), ['afterAiAndAllocatedServerCost',
      'afterCapitalOpportunityCost', 'tradingNet']) &&
    Object.values(empty.tiers).every(value => value === null) && text(empty.rule) &&
    Array.isArray(empty.unknowns) &&
    exact([...empty.unknowns].sort(), ['capitalOpportunityCostUsdt', 'serverAllocationUsd'])
}

function validOperations(ops, aiResearch, aiCost, scheduler) {
  const pipeline = ops?.proposalPipeline
  const separation = ops?.aiSeparation
  const usage = ops?.usageLedger
  const usageSummary = usage?.emptySummary
  const opsScheduler = ops?.scheduler
  const stages = ['ai_proposal', 'rule_check', 'isolated_replay', 'independent_oos',
    'adversarial_audit', 'demo_candidate']
  const tokenFields = ['cachedInputTokens', 'inputTokens', 'outputTokens', 'totalTokens']
  const nullableCount = value => value === null || count(value)
  const statusByItem = { Q31: 'scaffold_contract_only', Q32: 'local_implementation',
    Q33: 'local_implementation', Q34: 'local_implementation' }
  if (!isObject(ops) || ops.schemaVersion !== 'v12.round3.ops.v1' || ops.version !== 'V12.3' ||
      ops.round !== 3 || ops.mode !== 'offline' || !exact(ops.items, ['Q31', 'Q32', 'Q33', 'Q34']) ||
      ops.serverTouched !== false || ops.daemonRunning !== false ||
      !text(ops.tests) || !text(ops.testCommand) ||
      !isObject(ops.permissions) ||
      !exact(Object.keys(ops.permissions).sort(), ['aiOverride', 'live', 'orders', 'realTradePromotion']) ||
      !Object.values(ops.permissions).every(value => value === false) ||
      !strings(ops.limitations) || ops.limitations.length < 8 ||
      !isObject(ops.itemSummary) ||
      !Object.keys(statusByItem).every(item => ops.itemSummary[item]?.status === statusByItem[item] &&
        text(ops.itemSummary[item]?.entrypoint) && text(ops.itemSummary[item]?.proof) &&
        (item !== 'Q31' || text(ops.itemSummary[item]?.limit)))) return false
  const pipelineValid = isObject(pipeline) && pipeline.implementationStatus === 'scaffold_contract_only' &&
    exact(pipeline.stages, stages) && pipeline.stageCount === stages.length &&
    pipeline.promotionTarget === 'demo_candidate_only' && pipeline.realTradePromotion === false &&
    pipeline.aiCanExecuteCode === false && pipeline.aiCanChangeRiskOrPermissions === false &&
    pipeline.failureRecorded === true && pipeline.skippedStagePolicy === 'reject' &&
    pipeline.outOfOrderStagePolicy === 'reject' && isObject(pipeline.proposalSchema) &&
    text(pipeline.proposalSchemaVersion) && text(pipeline.resultSchemaVersion) &&
    text(pipeline.failureLogSchemaVersion) && text(pipeline.optionalFailureLog) &&
    strings(pipeline.conditionOperators) && strings(pipeline.safeFormulaFunctions) &&
    isObject(pipeline.bundledRunners) &&
    exact(Object.keys(pipeline.bundledRunners).sort(), ['adversarialAudit', 'aiProvider', 'demoExecution',
      'independentOutOfSample', 'isolatedBacktest', 'proposalSchemaAndRuleCheck']) &&
    pipeline.bundledRunners.proposalSchemaAndRuleCheck === true &&
    ['adversarialAudit', 'aiProvider', 'independentOutOfSample', 'isolatedBacktest', 'demoExecution']
      .every(key => pipeline.bundledRunners[key] === false) &&
    exact(pipeline.handlersRequiredFor, ['isolated_replay', 'independent_oos',
      'adversarial_audit', 'demo_candidate'])
  if (!pipelineValid || !isObject(separation) || separation.advisoryOnly !== true ||
      separation.advisoryCannotMutateDecision !== true || separation.aiOverride !== false ||
      separation.orders !== false || separation.live !== false || count(separation.defaultCalls) !== true ||
      nonnegative(separation.payBudgetUsd) !== true || !text(separation.decisionHashAlgorithm) ||
      !text(separation.decisionHashCanonicalization) || !text(separation.advisoryEnvelopeSchemaVersion) ||
      !strings(separation.entrypoints) || !isObject(separation.policy)) return false
  const aiPolicy = separation.policy
  if (aiPolicy.aiOverride !== false || aiPolicy.orders !== false || aiPolicy.live !== false ||
      aiPolicy.providerConfigured !== false || aiPolicy.pricingConfigured !== false ||
      aiPolicy.model !== null || aiPolicy.projectedProjectCostUsd !== null ||
      aiPolicy.serverAllocationUsd !== null || aiPolicy.serverCostUsd !== null ||
      !count(aiPolicy.activeReservations) || typeof aiPolicy.budgetViolation !== 'boolean' ||
      !count(aiPolicy.calls) || !count(aiPolicy.recordedCalls) ||
      !nonnegative(aiPolicy.overspendDelta) || !nonnegative(aiPolicy.payBudgetUsd) ||
      !nonnegative(aiPolicy.remainingUsd) || !nonnegative(aiPolicy.reservedUsd) ||
      aiPolicy.calls !== separation.defaultCalls || aiPolicy.recordedCalls !== aiPolicy.calls ||
      aiPolicy.payBudgetUsd !== separation.payBudgetUsd) return false
  if (!isObject(usage) || usage.schemaVersion !== 'v12.round3.ai-usage.v1' ||
      count(usage.defaultCalls) !== true || nonnegative(usage.defaultDailyBudgetUsd) !== true ||
      usage.hardDailyCap !== true || usage.reservationModel !==
        'reserve worst-case before provider call and settle actual usage' ||
      usage.unknownPricingBlocksCall !== true || usage.zeroBudgetBlocksCall !== true ||
      usage.alwaysRecordsActualCallOnProviderReturn !== true ||
      usage.reservationOverrunRecordedAsViolation !== true ||
      usage.overspendDeltaField !== 'overspendDelta' ||
      usage.concurrencyControl !== 'threading.RLock' || usage.idempotencyCache !== true ||
      usage.recordsCacheHits !== true || usage.recordsModel !== true ||
      usage.recordsTokensWhenReported !== true || usage.estimatedCostWhenPricesSupplied !== true ||
      !text(usage.cacheHitMethod) || usage.cacheMismatchPolicy !== 'reject' ||
      !exact(usage.cacheKeyFields, ['idempotencyKey', 'requestDigest']) ||
      !exact(usage.requestDigestInputs, ['decision', 'prompt', 'context', 'model', 'code', 'params']) ||
      !strings(usage.priceFields) || !strings(usage.tokenFields) ||
      !exact([...usage.tokenFields].sort(), [...tokenFields].sort()) ||
      !Array.isArray(usage.snapshotRestores) || usage.snapshotRestores.length < 8 ||
      usage.serverCostDefaultUsd !== null || usage.serverAllocationDefaultUsd !== null ||
      usage.serverCostConfiguredOnlyByCaller !== true || usage.unknownCost !== null) return false
  if (!isObject(usageSummary) || usageSummary.schemaVersion !== usage.schemaVersion ||
      usageSummary.currency !== 'USD' || !count(usageSummary.calls) ||
      !count(usageSummary.usageReportedCalls) || !count(usageSummary.activeReservations) ||
      !count(usageSummary.budgetViolations) || !count(usageSummary.cacheHits) ||
      !count(usageSummary.idempotencyHits) ||
      !['availableToReserveUsd', 'dailyBudgetUsd', 'estimatedCostUsd', 'overspendDelta',
        'remainingUsd', 'reservedUsd', 'spentUsd'].every(key => nonnegative(usageSummary[key])) ||
      usageSummary.budgetKnown !== true || typeof usageSummary.budgetViolation !== 'boolean' ||
      usageSummary.costKnown !== true || usageSummary.hardCap !== true ||
      usageSummary.hardCapEnforcedBeforeCall !== true || !text(usageSummary.day) ||
      usageSummary.serverAllocationKnown !== false || usageSummary.serverAllocationUsd !== null ||
      usageSummary.serverCostKnown !== false || usageSummary.serverCostUsd !== null ||
      usageSummary.totalCostUsd !== null || usageSummary.model !== null ||
      !isObject(usageSummary.models) || !isObject(usageSummary.tokens) ||
      !tokenFields.every(key => nullableCount(usageSummary.tokens[key])) ||
      usageSummary.activeReservations !== aiPolicy.activeReservations ||
      usageSummary.budgetViolation !== aiPolicy.budgetViolation ||
      usageSummary.overspendDelta !== aiPolicy.overspendDelta ||
      usageSummary.remainingUsd !== aiPolicy.remainingUsd ||
      usageSummary.reservedUsd !== aiPolicy.reservedUsd ||
      usageSummary.calls !== aiPolicy.calls || usageSummary.calls !== usageSummary.usageReportedCalls ||
      usageSummary.cacheHits + usageSummary.idempotencyHits > usageSummary.calls ||
      usageSummary.spentUsd > usageSummary.dailyBudgetUsd + 1e-9 ||
      usageSummary.remainingUsd > usageSummary.dailyBudgetUsd + 1e-9 ||
      usageSummary.availableToReserveUsd > usageSummary.remainingUsd + 1e-9) return false
  if (!isObject(aiCost) || aiCost.schemaVersion !== usageSummary.schemaVersion ||
      aiCost.currency !== usageSummary.currency || aiCost.source !== 'ops.usageLedger + ops.aiSeparation' ||
      aiCost.calls !== usageSummary.calls || aiCost.cacheHits !== usageSummary.cacheHits ||
      aiCost.idempotencyHits !== usageSummary.idempotencyHits ||
      aiCost.dailyBudgetUsd !== usageSummary.dailyBudgetUsd ||
      aiCost.paidBudgetUsd !== separation.payBudgetUsd ||
      aiCost.spentUsd !== usageSummary.spentUsd ||
      aiCost.estimatedCostUsd !== usageSummary.estimatedCostUsd ||
      aiCost.remainingUsd !== usageSummary.remainingUsd ||
      aiCost.totalCostUsd !== usageSummary.totalCostUsd ||
      aiCost.serverCostUsd !== usageSummary.serverCostUsd ||
      aiCost.serverCostUsdt !== aiCost.serverCostUsd ||
      aiCost.paidBudgetUsdt !== aiCost.paidBudgetUsd ||
      aiCost.spentUsdt !== aiCost.spentUsd ||
      aiCost.remainingBudgetUsdt !== aiCost.remainingUsd ||
      aiCost.budgetKnown !== true || aiCost.costKnown !== true ||
      aiCost.hardDailyCap !== true || aiCost.unknownCost !== null ||
      !isObject(aiCost.tokens) ||
      !tokenFields.every(key => aiCost.tokens[key] === usageSummary.tokens[key]) ||
      aiCost.spentUsd > aiCost.paidBudgetUsd + 1e-9 ||
      aiCost.paidBudgetUsd > aiCost.dailyBudgetUsd + 1e-9 ||
      !text(aiCost.status) || !text(aiCost.note)) return false
  if (aiResearch.calls !== separation.defaultCalls ||
      aiResearch.proposalPipelineAvailable !== false ||
      aiResearch.proposalPipelineContractPresent !== true ||
      aiResearch.proposalPipelineAssessment !== 'scaffold_contract_only_no_execution_evidence' ||
      aiResearch.executionEvidence !== false ||
      aiResearch.providerConfigured !== separation.policy.providerConfigured ||
      aiResearch.available !== separation.policy.providerConfigured ||
      !exact(aiResearch.pipeline.stages, pipeline.stages) ||
      aiResearch.pipeline.stageCount !== pipeline.stageCount ||
      aiResearch.pipeline.proposalSchemaVersion !== pipeline.proposalSchemaVersion ||
      aiResearch.pipeline.resultSchemaVersion !== pipeline.resultSchemaVersion ||
      aiResearch.pipeline.promotionTarget !== pipeline.promotionTarget ||
      aiResearch.pipeline.realTradePromotion !== pipeline.realTradePromotion ||
      aiResearch.pipeline.aiCanExecuteCode !== pipeline.aiCanExecuteCode ||
      aiResearch.pipeline.aiCanChangeRiskOrPermissions !== pipeline.aiCanChangeRiskOrPermissions) return false
  if (!validOpsEconomics(ops.economics, usageSummary)) return false
  const schedulerFieldsValid = isObject(opsScheduler) &&
    exact(opsScheduler.cadences, schedulerCadences) &&
    Array.isArray(opsScheduler.jobs) && opsScheduler.jobs.length === opsScheduler.cadences.length &&
    opsScheduler.daemonRunning === false && opsScheduler.realtimeWatchIncluded === true &&
    opsScheduler.taskIdDeduplication === true && opsScheduler.deterministicTaskIds === true &&
    opsScheduler.deferredSlotsPersisted === true && opsScheduler.deferredCatchUpAcrossDays === true &&
    opsScheduler.pendingDeferredStateField === 'deferredTasks' &&
    opsScheduler.missingDataPausesRelatedJobs === true && opsScheduler.recoveryResumes === true &&
    opsScheduler.recoveryClearedOnlyAfterSuccess === true && opsScheduler.defaultDryRun === true &&
    opsScheduler.localPlanStatus === 'planned' && opsScheduler.localPlanConsumesDedupe === false &&
    text(opsScheduler.missingExternalHandlerPolicy) && opsScheduler.invalidExternalStatusPolicy === 'failed' &&
    text(opsScheduler.exampleStateExecutionMode) && text(opsScheduler.cli) &&
    opsScheduler.defaultMaxJobs === opsScheduler.jobs.length &&
    positive(opsScheduler.defaultComputeBudget) && text(opsScheduler.stopDate) &&
    text(opsScheduler.stopAt) && Number.isFinite(Date.parse(opsScheduler.stopAt)) &&
    text(opsScheduler.allCadencesExampleAsOf) &&
    Number.isFinite(Date.parse(opsScheduler.allCadencesExampleAsOf)) &&
    text(opsScheduler.statePath) && text(opsScheduler.taskIdFormat) &&
    opsScheduler.jobs.every((item, index) => isObject(item) && text(item.cadence) &&
      item.cadence === schedulerCadences[index] && text(item.jobKey) &&
      text(item.description) && text(item.trigger) && positive(item.computeUnits) &&
      finite(item.priority) && strings(item.requires))
  if (!schedulerFieldsValid || !isObject(scheduler) || scheduler.source !== 'ops.scheduler' ||
      scheduler.item !== 'Q34' || scheduler.status !== 'local_implementation' ||
      scheduler.available !== true || scheduler.implemented !== true ||
      scheduler.daemonRunning !== false || scheduler.serverTouched !== false ||
      scheduler.thisRunPersistedState !== false || scheduler.state !== 'implemented_offline_not_started' ||
      (scheduler.lastRunAt !== null && !timestamp(scheduler.lastRunAt)) ||
      (scheduler.nextRunAt !== null && !timestamp(scheduler.nextRunAt)) ||
      !exact(scheduler.cadences, opsScheduler.cadences) ||
      !Array.isArray(scheduler.jobs) || scheduler.jobs.length !== opsScheduler.jobs.length ||
      !scheduler.jobs.every((item, index) => isObject(item) && text(item.cadence) &&
        text(item.jobKey) && text(item.description) && text(item.trigger) &&
        positive(item.computeUnits) && finite(item.priority) && strings(item.requires) &&
        item.cadence === opsScheduler.jobs[index].cadence &&
        item.jobKey === opsScheduler.jobs[index].jobKey &&
        item.description === opsScheduler.jobs[index].description &&
        item.priority === opsScheduler.jobs[index].priority &&
        near(item.computeUnits, opsScheduler.jobs[index].computeUnits) &&
        exact(item.requires, opsScheduler.jobs[index].requires)) ||
      scheduler.defaultMaxJobs !== opsScheduler.defaultMaxJobs ||
      scheduler.defaultComputeBudget !== opsScheduler.defaultComputeBudget ||
      scheduler.deterministicTaskIds !== opsScheduler.deterministicTaskIds ||
      scheduler.taskIdDeduplication !== true || scheduler.missingDataPausesRelatedJobs !== true ||
      scheduler.recoveryResumes !== true || scheduler.statePath !== opsScheduler.statePath ||
      scheduler.exampleStatePath !== opsScheduler.exampleStatePath ||
      scheduler.persistence !== opsScheduler.persistence ||
      scheduler.stateSchemaVersion !== opsScheduler.stateSchemaVersion ||
      scheduler.resultSchemaVersion !== opsScheduler.resultSchemaVersion ||
      scheduler.stopDate !== opsScheduler.stopDate || scheduler.stopAt !== opsScheduler.stopAt ||
      scheduler.taskIdFormat !== opsScheduler.taskIdFormat || !text(scheduler.note)) return false
  return true
}

function validSummaryOps(summary, d) {
  const item = summary?.ops
  const ops = d.ops
  return isObject(item) && item.schemaVersion === ops.schemaVersion &&
    exact(item.items, ops.items) && item.proposalPipelineStages === ops.proposalPipeline.stageCount &&
    item.aiPipelineAssessment === d.aiResearch.proposalPipelineAssessment &&
    item.aiPipelineExecutionEvidence === d.aiResearch.executionEvidence &&
    item.promotionTarget === ops.proposalPipeline.promotionTarget &&
    item.aiCalls === ops.usageLedger.emptySummary.calls &&
    item.aiPaidBudgetUsd === ops.aiSeparation.payBudgetUsd &&
    item.serverCostUsd === ops.usageLedger.emptySummary.serverCostUsd &&
    exact(item.schedulerCadences, ops.scheduler.cadences) &&
    item.schedulerJobCount === ops.scheduler.jobs.length &&
    item.daemonRunning === ops.daemonRunning && item.serverTouched === ops.serverTouched
}

function validBoundary(d) {
  const boundary = d.accountPositionBoundary
  const summary = d.summary
  const deterministic = d.q32Deterministic
  const staleClaim = ['维持', '空仓'].join('')
  const statementValid = value => text(value) && value.includes('不建议新增仓位') &&
    value.includes('未核验') && !value.includes(staleClaim)
  return isObject(boundary) && boundary.accountPositionsVerified === false &&
    boundary.offlineRecommendation === 'no_new_positions' &&
    statementValid(boundary.statementZh) && text(boundary.statementEn) &&
    boundary.statementEn === 'offline does not recommend new positions; current account positions not verified' &&
    summary.accountPositionsVerified === false &&
    summary.offlineRecommendation === 'no_new_positions' &&
    summary.decision === boundary.statementZh && summary.statementEn === boundary.statementEn &&
    statementValid(deterministic.actualDecision) &&
    deterministic.accountPositionsVerified === false &&
    deterministic.offlineRecommendation === 'no_new_positions' &&
    deterministic.statementEn === boundary.statementEn
}

function valid(d) {
  if (!isObject(d) || d.schemaVersion !== 'V12.3-round3-4' || d.version !== 'V12.3' ||
      d.round !== 3 || d.mode !== 'offline' || d.promotion !== false ||
      d.permissions?.orders !== false || d.permissions?.live !== false ||
      d.permissions?.aiOverride !== false || !hash(d.id) || d.id !== d.fingerprint ||
      !text(d.manifest) || !d.manifest.includes(d.id) ||
      !strings(d.limitations) || d.limitations.length < 8 ||
      !validData(d.data) || !validEconomics(d.economics) ||
      !validSizing(d.q23Sizing) || !validPortfolio(d.q24Portfolio, d.q23Sizing, d.economics) ||
      !validOpportunity(d.q25Opportunity, d.q24Portfolio) ||
      !validScenarioSummary(d.economics.capitalOpportunityScenarios,
        d.q25Opportunity.holdingHours, d.q25Opportunity.rankedCount) ||
      !validFunding(d.q26Funding) || !validTimeframes(d.q27Timeframes, d.summary) ||
      !validCostGate(d.q28CostGate, d.q25Opportunity) ||
      !validFactors(d.q29Factors, d.summary) ||
      !validCross(d.q30CrossMarket, d.summary) ||
      !validDeterministic(d.aiResearch, d.q32Deterministic, d.q25Opportunity,
        d.q28CostGate, d.q24Portfolio.allocationResult) ||
      !validOperations(d.ops, d.aiResearch, d.aiCost, d.scheduler)) return false
  const summary = d.summary
  if (!isObject(summary) || !text(summary.decision) || summary.promotion !== false ||
      !validBoundary(d) ||
      !Array.isArray(summary.promoted) || summary.promoted.length !== 0 ||
      !text(summary.deterministicDecision) ||
      summary.deterministicDecision !== d.q32Deterministic.actualDecision ||
      !count(summary.costGatePassed) ||
      summary.costGatePassed !== d.q28CostGate.summary.passedBothGates ||
      summary.costGatePassed !== d.q25Opportunity.candidates.filter(item => item.gatePass).length ||
      !count(summary.opportunityEligible) ||
      summary.opportunityEligible !== d.q25Opportunity.eligibleCount ||
      !Array.isArray(summary.ranked) || !Array.isArray(summary.crossMarketUnavailable) ||
      !Array.isArray(summary.factorMissingData) || !isObject(summary.fundingSupported)) return false
  return validRankedSummary(summary, d) && validSummarySections(summary, d) &&
    validSummaryOps(summary, d) &&
    JSON.stringify(d.q28CostGate.capitalOpportunityScenarios) ===
      JSON.stringify(d.economics.capitalOpportunityScenarios)
}

function validRankedSummary(summary, d) {
  const rows = d.q25Opportunity.candidates
  return summary.ranked.length === rows.length && summary.ranked.every((item, index) => {
    const candidate = rows[index]
    return isObject(item) && item.rank === candidate.rank && item.symbol === candidate.symbol &&
      item.side === candidate.side && item.eligible === candidate.eligible &&
      near(item.score, candidate.score) && text(item.reason)
  })
}

function validSummarySections(summary, d) {
  return JSON.stringify(summary.fundingSupported) === JSON.stringify(d.q26Funding.summary) &&
    JSON.stringify(summary.factorGrades) === JSON.stringify(d.q29Factors.gradeCounts) &&
    exact([...summary.factorMissingData].sort(), [...d.q29Factors.missingData].sort())
}

const report = computed(() => {
  const value = embedded ? props.offlineReport : latest.value
  return valid(value) ? value : null
})

const candidates = computed(() => report.value?.q25Opportunity.candidates ?? [])
const selectedCandidate = computed(() => candidates.value.find(item => item.instance === choice.value) ?? candidates.value[0])
const selectedEvaluation = computed(() => report.value?.q28CostGate.evaluations
  .find(item => item.instance === selectedCandidate.value?.instance) ?? report.value?.q28CostGate.evaluations[0])
const selectedProduct = computed(() => report.value?.q23Sizing.products
  .find(item => item.symbol === sizeChoice.value) ?? report.value?.q23Sizing.products[0])
const selectedFunding = computed(() => report.value?.q26Funding.products[fundingChoice.value] ??
  report.value?.q26Funding.products.BTC)
const allocationRows = computed(() => {
  const result = report.value?.q24Portfolio.allocationResult
  return result ? [...result.decisions, ...result.rejected].sort((left, right) => left.rank - right.rank) : []
})
const leverageByProduct = computed(() => {
  const check = report.value?.q24Portfolio.allocationResult.leverageCheck
  const configured = check?.byProduct ?? {}
  return symbols.map(symbol => ({ symbol, leverage: configured[symbol] ?? check?.maxLeverage }))
})
const factorFilters = computed(() => {
  const rows = report.value?.q29Factors.factors ?? []
  const result = [
    { id: 'all', label: '全部因子', count: rows.length },
    { id: 'available', label: '已检验', count: rows.filter(item => item.available).length },
  ]
  for (const grade of ['C', 'D', 'X']) {
    const amount = rows.filter(item => item.grade === grade).length
    if (amount) result.push({ id: grade, label: `${grade} · ${gradeNames[grade]}`, count: amount })
  }
  return result
})
const filteredFactors = computed(() => {
  const rows = report.value?.q29Factors.factors ?? []
  if (factorFilter.value === 'all') return rows
  if (factorFilter.value === 'available') return rows.filter(item => item.available)
  return rows.filter(item => item.grade === factorFilter.value)
})
const selectedFactor = computed(() => filteredFactors.value.find(item => item.id === factorChoice.value) ??
  filteredFactors.value[0])
const selectedLead = computed(() => report.value?.q30CrossMarket.leadLag[leadChoice.value] ??
  report.value?.q30CrossMarket.leadLag.btcLeadsQqq)
const mainStart = computed(() => report.value?.data.periods['4H'].start)
const mainEnd = computed(() => report.value?.data.periods['4H'].end)

const amount = (value, digits = 3) => finite(value) ? value.toFixed(digits) : '—'
const usd = (value, digits = 2) => value == null ? '未知' : `${amount(value, digits)} USD`
const compact = value => finite(value) ? value.toLocaleString('zh-CN', { maximumFractionDigits: 4 }) : '—'
const bps = value => finite(value) ? `${value >= 0 ? '+' : ''}${value.toFixed(1)} bp` : '—'
const rawBps = value => finite(value) ? `${value.toFixed(1)} bp` : '—'
const percent = value => finite(value) ? `${(value * 100).toFixed(2)}%` : '—'
const signedAmount = value => finite(value) ? `${value >= 0 ? '+' : ''}${value.toFixed(3)}` : '—'
const tone = value => !finite(value) ? '' : value < 0 ? 'loss' : value > 0 ? 'gain' : ''
const direction = value => value === 1 ? '多' : value === -1 ? '空' : '等待'
const actionName = value => ({ approve: '批准', reduce: '缩减', reject: '拒绝', approved: '批准', reduced: '缩减', rejected: '拒绝' }[value] ?? value)
const reasonName = value => reasonNames[value] ?? value
const gradeClass = value => `grade ${String(value).toLowerCase()}`
const boolName = (value, yes = '是', no = '否') => value ? yes : no
const stateName = value => ({ implemented_offline_not_started: '本地已实现 · 尚未启动' }[value] ?? value)
const cadenceName = value => cadenceNames[value] ?? value
const jobName = value => jobNames[value.jobKey] ?? value.description
const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hour12: false,
})
const stamp = value => timestamp(value) ? clock.format(value) : '—'
const range = value => {
  const first = value.lags[0]
  const best = value.lags.find(item => item.lagBars === value.bestTrainLagBars) ?? first
  return { first, best }
}

const controller = new AbortController()
async function refresh() {
  if (embedded || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/round-three', {
      signal: controller.signal, timeout: 12000,
    })
    if (controller.signal.aborted) return
    if (!valid(data)) throw new Error()
    latest.value = data
  } catch (err) {
    if (controller.signal.aborted) return
    latest.value = null
    const status = err.response?.status
    error.value = [401, 403].includes(status) ? '当前账户无权查看第三轮研究。' :
      [404, 503].includes(status) ? '第三轮结果暂不可用，请检查本机报告和登录服务。' :
        '第三轮结果读取失败或校验未通过。'
  } finally {
    loading.value = false
  }
}
onMounted(() => { if (!embedded) refresh() })
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="round-three" aria-label="V12 第三轮小资金、决策与 AI">
    <header>
      <h2>小资金与 AI 决策 <small>V12 · 第三轮</small></h2>
      <span class="badge">本地离线 · 不建议新增仓位 · 只读</span>
      <small v-if="report" class="stamp">
        共同样本　{{ stamp(mainStart) }} 至 {{ stamp(mainEnd) }} 北京时间
      </small>
      <button v-if="!embedded" type="button" class="outline-action" :disabled="loading" @click="refresh">
        {{ loading ? '读取中…' : '重新读取' }}
      </button>
    </header>

    <p v-if="error || (embedded && !report)" role="alert" class="panel block loss">
      {{ error || '此离线报告未通过校验，无法展示。' }}
    </p>

    <template v-if="report">
      <section class="console" aria-label="第三轮结论总览">
        <div class="console-lead">
          <small>统一验证本金</small>
          <strong>{{ report.economics.capitalUsdt }} <em>USDT</em></strong>
          <span>模拟盘与实盘分账 · 不推断当前账户为空仓</span>
        </div>
        <div class="console-decision">
          <small>研究结论</small>
          <h3>{{ report.summary.decision }}</h3>
          <p>{{ report.summary.deterministicDecision }}</p>
        </div>
        <dl class="console-metrics">
          <div><dt>机会入选 / 排序</dt><dd>{{ report.summary.opportunityEligible }} / {{ report.q25Opportunity.rankedCount }}</dd></div>
          <div><dt>成本闸门通过 / 评估</dt><dd>{{ report.summary.costGatePassed }} / {{ report.q28CostGate.summary.evaluated }}</dd></div>
          <div><dt>因子等级 C / D / X</dt><dd>{{ report.q29Factors.gradeCounts.C ?? 0 }} / {{ report.q29Factors.gradeCounts.D ?? 0 }} / {{ report.q29Factors.gradeCounts.X ?? 0 }}</dd></div>
          <div><dt>周期最优验证净额</dt><dd><span :class="tone(report.summary.bestTimeframeVariantOnTest.testNetUsdt)">{{ signedAmount(report.summary.bestTimeframeVariantOnTest.testNetUsdt) }}</span> <small>USDT</small></dd></div>
        </dl>
        <p class="console-foot">
          <span>权限：订单关闭</span><span>实盘关闭</span><span>AI 不可覆盖风控</span><span>零晋级</span>
          <span>报告 ID {{ report.id }}</span>
        </p>
      </section>

      <section class="boundary-banner" role="note" aria-label="账户持仓核验边界">
        <div>
          <span class="grade x">边界</span>
          <strong>{{ report.accountPositionBoundary.statementZh }}</strong>
        </div>
        <p>{{ report.accountPositionBoundary.statementEn }}</p>
        <div class="capability-grid">
          <span>offlineRecommendation = {{ report.accountPositionBoundary.offlineRecommendation }}</span>
          <span>accountPositionsVerified = {{ boolName(report.accountPositionBoundary.accountPositionsVerified) }}</span>
          <span>仅拒绝离线候选的新增建议</span>
          <span>不代表当前账户为空仓</span>
        </div>
      </section>

      <section class="panel block" aria-label="Q23 至 Q25 统一决策、多开与杠杆">
        <div class="section-head">
          <div>
            <span class="q">Q23–Q25</span>
            <h3>统一决策 · 多开与杠杆</h3>
          </div>
          <div class="chips">
            <span>200 USDT 核心规模</span>
            <span>共享风险预算</span>
            <span>同产品统一 {{ report.q24Portfolio.policy.maxLeverage }}× 杠杆</span>
          </div>
        </div>
        <p class="lead">研究结论先由确定性规则生成目标，再交组合风控批准、缩减或拒绝。多产品、同产品双向与各周期实例共用一份本金和风险额度，研究模块不能绕开统一决策下单。</p>

        <div class="metric-grid">
          <article>
            <small>Q23 · 单笔基准风险</small>
            <strong>{{ amount(report.q23Sizing.products[0].baseRiskBudgetUsdt, 2) }} USDT</strong>
            <span>全部风险预算合计 ≤ {{ amount(report.q24Portfolio.policy.totalRiskUsdt, 2) }} · 总名义 ≤ {{ amount(report.q24Portfolio.policy.grossUsdt, 0) }}</span>
          </article>
          <article>
            <small>Q24 · 单品 / 相关组风险</small>
            <strong>{{ amount(report.q24Portfolio.policy.productRiskUsdt, 0) }} USDT</strong>
            <span>QQQ 与 SPY 共同风险组上限 {{ amount(report.q24Portfolio.policy.correlatedRiskUsdt, 0) }} USDT</span>
          </article>
          <article>
            <small>Q24 · 多空与净敞口</small>
            <strong>{{ amount(report.q24Portfolio.policy.longUsdt, 0) }} / {{ amount(report.q24Portfolio.policy.shortUsdt, 0) }}</strong>
            <span>多头 / 空头名义上限 · 净敞口 {{
              amount(report.q24Portfolio.policy.netUsdt, 0)
            }} · 现金缓冲 ≥ {{ amount(report.q24Portfolio.policy.minimumCashBufferUsdt, 0) }}</span>
          </article>
          <article>
            <small>Q25 · 机会入选</small>
            <strong>{{ report.summary.opportunityEligible }} <em>/ {{ report.q25Opportunity.rankedCount }}</em></strong>
            <span>同时满足信号触发与安全成本后的净期望</span>
          </article>
        </div>

        <div class="split sizing">
          <div>
            <div class="subhead">
              <div><span class="q">Q23</span><h4>200 USDT 合约可成交性</h4></div>
              <span class="note">合约面值、步长、最小张数与止损距离共同决定仓位</span>
            </div>
            <div class="scroll" tabindex="0" aria-label="四个产品在 200 USDT 下的初始仓位">
              <table>
                <thead><tr><th>产品</th><th>停止距离</th><th>数量</th><th>名义 · USDT</th><th>计划风险</th><th>最小名义</th><th>资金占比</th><th>结论</th></tr></thead>
                <tbody>
                  <tr v-for="product in report.q23Sizing.products" :key="product.symbol" :class="{ chosen: selectedProduct.symbol === product.symbol }">
                    <th scope="row"><button type="button" :aria-pressed="selectedProduct.symbol === product.symbol" @click="sizeChoice = product.symbol">{{ product.symbol }}</button></th>
                    <td>{{ percent(product.stopRate) }}</td>
                    <td>{{ compact(product.contracts) }}</td>
                    <td>{{ amount(product.notionalUsdt, 2) }}</td>
                    <td>{{ amount(product.plannedRiskUsdt, 3) }}</td>
                    <td>{{ amount(product.minimumNotionalUsdt, 2) }}</td>
                    <td>{{ percent(product.capitalShare) }}</td>
                    <td><span :class="product.feasible ? 'ok' : 'bad'">{{ product.feasible ? '可执行' : '不可执行' }}</span></td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p>{{ report.q23Sizing.formula }}</p>
          </div>
          <aside aria-live="polite">
            <h4>{{ selectedProduct.symbol }} · {{ names[selectedProduct.symbol] }}</h4>
            <p>{{ selectedProduct.instrument }} · 最小步长 {{ compact(selectedProduct.lot) }} · 最小下单 {{ compact(selectedProduct.minimum) }}</p>
            <dl class="ledger">
              <dt>样本末价格</dt><dd>{{ compact(selectedProduct.priceAtEnd) }}</dd>
              <dt>ATR14 / 停止距离</dt><dd>{{ percent(selectedProduct.atrPct14) }} / {{ percent(selectedProduct.stopRate) }}</dd>
              <dt>往返成本率</dt><dd>{{ percent(selectedProduct.roundTripCostRate) }}</dd>
              <dt>步长名义 / 取整损耗</dt><dd>{{ amount(selectedProduct.lotNotionalUsdt, 3) }} / {{ amount(selectedProduct.roundingWasteUsdt, 3) }}</dd>
            </dl>
            <h5>0.25% / 0.5% / 1% 风险预算对照</h5>
            <div class="scenario-grid">
              <div v-for="scenario in selectedProduct.riskScenarios" :key="scenario.riskBudgetUsdt" :class="{ main: scenario.riskBudgetUsdt === selectedProduct.baseRiskBudgetUsdt }">
                <small>{{ amount(scenario.riskBudgetUsdt, 2) }} USDT</small>
                <b>{{ compact(scenario.contracts) }} 张</b>
                <span>风险 {{ amount(scenario.plannedRiskUsdt, 3) }}</span>
                <span>名义 {{ amount(scenario.notionalUsdt, 2) }}</span>
              </div>
            </div>
          </aside>
        </div>

        <div class="portfolio-block">
          <div class="subhead">
            <div><span class="q">Q24</span><h4>组合风控、多品种与统一杠杆</h4></div>
            <span class="note">离线候选已用总风险 {{ amount(report.q24Portfolio.allocationResult.used.riskUsdt ?? 0, 2) }} USDT · 目标 {{ actionName(report.q24Portfolio.allocationResult.status) }}</span>
          </div>
          <p class="scope-note">{{ report.q24Portfolio.allocationScope }}。当前账户实际持仓未核验，不能用本页推断真实余额、已有仓位或空仓。</p>
          <div class="capability-grid">
            <span>✓ 多产品并存</span>
            <span>✓ 同产品双向并存</span>
            <span>✓ 各实例杠杆一致</span>
            <span>✓ 共享多空、净额与风险预算</span>
            <span>✓ 批准 / 缩减 / 拒绝</span>
            <span>✓ 显式触发与成本闸门</span>
            <span>✓ 重算并校验计划风险</span>
            <span>✓ 未知仓位规模失败关闭</span>
          </div>
          <div class="leverage-grid">
            <div v-for="item in leverageByProduct" :key="item.symbol">
              <small>{{ item.symbol }}</small><strong>{{ compact(item.leverage) }}×</strong>
              <span>{{ report.q24Portfolio.allocationResult.leverageCheck.consistent ? '一致' : '冲突' }}</span>
            </div>
            <div class="opposite">
              <small>同产品双向实例</small>
              <strong>{{ report.q24Portfolio.allocationResult.sameProductOppositeSides.length || '—' }}</strong>
              <span>{{ report.q24Portfolio.allocationResult.sameProductOppositeSides.length ? report.q24Portfolio.allocationResult.sameProductOppositeSides.join(' / ') : '本轮未产生同时多空' }}</span>
            </div>
          </div>
          <div class="scroll portfolio-table" tabindex="0" aria-label="统一组合决策队列">
            <table>
              <thead><tr><th>序</th><th>产品 / 方向</th><th>信号</th><th>成本闸门</th><th>统一决定</th><th>数量</th><th>名义</th><th>计划风险</th><th>杠杆</th><th>原因</th></tr></thead>
              <tbody>
                <tr v-for="item in allocationRows" :key="item.instance">
                  <td>{{ item.rank }}</td>
                  <th scope="row">{{ item.symbol }} · {{ direction(item.side) }}</th>
                  <td>{{ item.triggered ? '已触发' : '未触发' }}</td>
                  <td><span :class="item.costGatePass ? 'ok' : 'bad'">{{ item.costGatePass ? '通过' : '拒绝' }}</span></td>
                  <td><span :class="item.decision === 'rejected' ? 'bad' : 'ok'">{{ actionName(item.decision) }}</span></td>
                  <td>{{ compact(item.contracts) }}</td>
                  <td>{{ amount(item.notionalUsdt, 2) }}</td>
                  <td>{{ amount(item.plannedRiskUsdt, 3) }}</td>
                  <td>{{ compact(item.leverage) }}×</td>
                  <td class="reason-cell">{{ (item.reasons ?? []).map(reasonName).join('；') || '组合批准' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <div class="opportunity-block">
          <div class="subhead">
            <div><span class="q">Q25</span><h4>机会优先级与放弃理由</h4></div>
            <span class="note">{{ report.q25Opportunity.decision }}</span>
          </div>
          <p class="scope-note">已有仓位比较：{{ report.q25Opportunity.correlationBasis }}。提供 {{ report.q25Opportunity.existingPositionsProvided }} 个已有仓位；候选占用 {{ amount(report.q25Opportunity.holdingHours, 0) }} 小时。</p>
          <div class="split opportunity">
            <div class="scroll" tabindex="0" aria-label="机会队列与评分">
              <table>
                <thead><tr><th>序</th><th>产品 / 方向</th><th>触发</th><th>成本闸门</th><th>预期净额</th><th>安全净额</th><th>评分</th><th>结论</th></tr></thead>
                <tbody>
                  <tr v-for="candidate in candidates" :key="candidate.instance" :class="{ chosen: selectedCandidate.instance === candidate.instance }">
                    <td>{{ candidate.rank }}</td>
                    <th scope="row"><button type="button" :aria-pressed="selectedCandidate.instance === candidate.instance" @click="choice = candidate.instance">{{ candidate.symbol }} · {{ direction(candidate.side) }}</button></th>
                    <td>{{ candidate.triggered ? '是' : '否' }}</td>
                    <td><span :class="candidate.gatePass ? 'ok' : 'bad'">{{ candidate.gatePass ? '通过' : '未过' }}</span></td>
                    <td :class="tone(candidate.expectedNetBps)">{{ bps(candidate.expectedNetBps) }}</td>
                    <td :class="tone(candidate.riskAdjustedNetBps)">{{ bps(candidate.riskAdjustedNetBps) }}</td>
                    <td :class="tone(candidate.score)">{{ amount(candidate.score, 2) }}</td>
                    <td>{{ candidate.eligible ? '入选' : '放弃' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <aside aria-live="polite">
              <h4>{{ selectedCandidate.symbol }} · {{ direction(selectedCandidate.side) }} <small>#{{ selectedCandidate.rank }}</small></h4>
              <p>{{ selectedCandidate.reason }}</p>
              <dl class="ledger">
                <dt>预期毛收益 / 预期净额</dt><dd :class="tone(selectedCandidate.expectedNetBps)">{{ bps(selectedCandidate.expectedGrossBps) }} / {{ bps(selectedCandidate.expectedNetBps) }}</dd>
                <dt>估计误差 / 尾部准备</dt><dd>{{ rawBps(selectedCandidate.uncertaintyBps) }} / {{ rawBps(selectedCandidate.tailReserveBps) }}</dd>
                <dt>安全净额</dt><dd :class="tone(selectedCandidate.riskAdjustedNetBps)"><b>{{ bps(selectedCandidate.riskAdjustedNetBps) }}</b></dd>
                <dt>预期净额 · USDT</dt><dd :class="tone(selectedCandidate.expectedNetBps)">{{ finite(selectedCandidate.expectedNetBps) ? amount(selectedCandidate.expectedNetUsdt, 3) : '—' }}</dd>
                <dt>潜在损失 / 边际风险</dt><dd>{{ amount(selectedCandidate.potentialLossUsdt, 3) }} / {{ amount(selectedCandidate.marginalRiskUsdt, 3) }}</dd>
                <dt>训练观测 / 可靠性</dt><dd>{{ selectedCandidate.trainingObservations }} / {{ percent(selectedCandidate.reliability) }}</dd>
                <dt>已有仓位相关 / 最大相关</dt><dd>{{ amount(selectedCandidate.correlation, 2) }} / {{ amount(selectedCandidate.correlationMaxAbs, 2) }} · {{ selectedCandidate.correlationComparison.reason }}</dd>
                <dt>市场相关参考 / 占用时间</dt><dd>{{ amount(selectedCandidate.marketCorrelationContext, 2) }} / {{ amount(selectedCandidate.holdingHours, 0) }} 小时</dd>
                <dt>数量 / 名义 / 计划风险</dt><dd>{{ compact(selectedCandidate.contracts) }} / {{ amount(selectedCandidate.notionalUsdt, 2) }} / {{ amount(selectedCandidate.plannedRiskUsdt, 3) }}</dd>
              </dl>
              <h5>评分分解</h5>
              <dl class="components">
                <div v-for="key in ['dailyEdge', 'edgeRatio', 'reliability', 'liquidity', 'correlationPenalty', 'spreadPenalty', 'holdingPenalty', 'marginalRiskPenalty']" :key="key">
                  <dt>{{ key }}</dt><dd :class="tone(selectedCandidate.scoreComponents[key])">{{ amount(selectedCandidate.scoreComponents[key], 2) }}</dd>
                </div>
              </dl>
              <p>评分先看成本后净期望、潜在损失、信号可靠性、流动性、已有仓位相关性和资金占用。未提供现有仓位时，相关性按 0 处理，不能据此证明分散化；当前账户实际持仓仍未核验。</p>
            </aside>
          </div>
          <dl class="formula-grid">
            <div v-for="(value, key) in report.q25Opportunity.formula" :key="key"><dt>{{ key }}</dt><dd>{{ value }}</dd></div>
          </dl>
        </div>
      </section>

      <section class="panel block" aria-label="Q27 至 Q28 周期分工与交易前成本闸门">
        <div class="section-head">
          <div>
            <span class="q">Q27–Q28</span>
            <h3>周期分工与交易前成本闸门</h3>
          </div>
          <div class="chips"><span>辅助周期须证明独立增量</span><span>计算估计误差与尾部风险</span></div>
        </div>

        <div class="timeframe-block">
          <div class="subhead">
            <div><span class="q">Q27</span><h4>五周期角色交接</h4></div>
            <span class="note">{{ report.q27Timeframes.conclusion }}</span>
          </div>
          <p class="scope-note">边际贡献口径：{{ report.q27Timeframes.marginalContributionBasis }}。所有判断仅报告内部两段算术差，不声称统计显著，也不自动接入主策略。</p>
          <div class="role-chain" aria-label="多周期职责分工">
            <article v-for="(role, index) in roleMeta" :key="role.key" :class="{ core: role.core }">
              <span>{{ index + 1 }}</span>
              <small>{{ role.key }}</small>
              <b>{{ role.title }}</b>
              <p>{{ role.detail }}</p>
              <code>{{ report.q27Timeframes.roleDefinitions[role.key] }}</code>
            </article>
          </div>
          <div class="scroll" tabindex="0" aria-label="四市场最新周期角色状态">
            <table>
              <thead><tr><th>产品</th><th>1W 长期方向</th><th>1D 环境 / 风险</th><th>4H 核心机会</th><th>1H 确认</th><th>15m 流动性</th></tr></thead>
              <tbody>
                <tr v-for="(item, symbol) in report.q27Timeframes.latestRoles" :key="symbol">
                  <th scope="row">{{ symbol }} · {{ names[symbol] }}</th>
                  <td>{{ direction(item.weekly.side) }} · {{ percent(item.weekly.return) }}</td>
                  <td>{{ item.daily.level }} · 缩放 {{ compact(item.daily.riskScale) }} · 回撤 {{ percent(item.daily.drawdown20) }}</td>
                  <td>{{ direction(item.opportunity4H.side) }} · 趋势 {{ compact(item.opportunity4H.trend) }} / 突破 {{ compact(item.opportunity4H.breakout) }}</td>
                  <td><span :class="item.hourly.confirmed ? 'ok' : 'bad'">{{ item.hourly.confirmed ? '确认' : '未确认' }}</span> · {{ direction(item.hourly.side) }}</td>
                  <td><span :class="item.liquidity15m.liquid ? 'ok' : 'bad'">{{ item.liquidity15m.liquid ? '充足' : '不足' }}</span> · 比率 {{ amount(item.liquidity15m.ratio, 2) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="verdict-grid">
            <article v-for="verdict in report.q27Timeframes.roleVerdicts" :key="verdict.role">
              <div><b>{{ verdict.label }}</b><span :class="verdict.supportedInBothPeriods ? 'ok' : 'bad'">{{ verdict.supportedInBothPeriods ? '两段算术差为正' : '未证明正边际贡献' }}</span></div>
              <p>{{ verdict.treatment }} − {{ verdict.control }} · {{ verdict.status }} · 统计显著声明：{{ boolName(verdict.statisticalSignificanceClaimed) }}</p>
              <dl><dt>训练增量</dt><dd :class="tone(verdict.trainDeltaUsdt)">{{ signedAmount(verdict.trainDeltaUsdt) }}</dd>
                <dt>验证增量</dt><dd :class="tone(verdict.testDeltaUsdt)">{{ signedAmount(verdict.testDeltaUsdt) }}</dd></dl>
            </article>
          </div>
          <div class="scroll" tabindex="0" aria-label="单周期与多周期消融结果">
            <table>
              <thead><tr><th>变体</th><th>启用的辅助周期</th><th>训练净额</th><th>验证净额</th><th>全样本净额</th><th>相对 4H 验证增量</th><th>验证成交</th><th>验证回撤</th></tr></thead>
              <tbody>
                <tr v-for="variant in report.q27Timeframes.variants" :key="variant.key" :class="{ chosen: report.summary.bestTimeframeVariantOnTest.key === variant.key }">
                  <th scope="row">{{ variant.name }}</th>
                  <td><span v-for="(enabled, key) in variant.gates" :key="key" class="gate-tag" :class="{ off: !enabled }">{{ gateNames[key] }}</span></td>
                  <td :class="tone(variant.train.netUsdt)">{{ signedAmount(variant.train.netUsdt) }}</td>
                  <td :class="tone(variant.test.netUsdt)"><b>{{ signedAmount(variant.test.netUsdt) }}</b></td>
                  <td :class="tone(variant.all.netUsdt)">{{ signedAmount(variant.all.netUsdt) }}</td>
                  <td :class="tone(variant.differenceVsBaseline.testNetUsdt)">{{ signedAmount(variant.differenceVsBaseline.testNetUsdt) }}</td>
                  <td>{{ variant.test.trades }}</td><td>{{ amount(variant.test.maxClosedDrawdownUsdt, 3) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>完整五周期在内部验证段的成本后净额为 {{ signedAmount(report.summary.bestTimeframeVariantOnTest.testNetUsdt) }} USDT、成交 {{ report.summary.bestTimeframeVariantOnTest.testTrades }} 笔，但训练段为 {{ signedAmount(report.summary.bestTimeframeVariantOnTest.trainNetUsdt) }} USDT，且样本有限，不能据此接入主策略或晋级。</p>
        </div>

        <div class="cost-gate-block">
          <div class="subhead">
            <div><span class="q">Q28</span><h4>交易前经济净期望</h4></div>
            <span class="note">{{ report.q28CostGate.summary.decision }}</span>
          </div>
          <div class="cost-assumptions">
            <div><small>佣金 / 单边</small><strong>{{ compact(report.q28CostGate.policy.commissionBpsPerSide) }} bp</strong></div>
            <div><small>买卖价差 / 单边</small><strong>{{ compact(report.q28CostGate.policy.spreadBpsPerSide) }} bp</strong></div>
            <div><small>滑点 / 单边</small><strong>{{ compact(report.q28CostGate.policy.slippageBpsPerSide) }} bp</strong></div>
            <div><small>直接往返成本</small><strong>{{ compact(report.q28CostGate.policy.roundTripDirectBps) }} bp</strong></div>
            <div><small>执行失败损耗</small><strong>{{ compact(report.q28CostGate.policy.failureProbability * 100) }}% × {{ compact(report.q28CostGate.policy.failureLossBps) }} bp</strong></div>
            <div><small>资金机会成本</small><strong>{{ percent(report.q28CostGate.policy.capitalOpportunityAnnual) }} / 年</strong></div>
          </div>
          <code class="formula-line">{{ report.q28CostGate.formula }}</code>
          <div class="gate-summary">
            <div><small>评估候选</small><b>{{ report.q28CostGate.summary.evaluated }}</b></div>
            <div><small>预期净额通过</small><b>{{ report.q28CostGate.summary.passedExpectedNet }}</b></div>
            <div><small>安全净额通过</small><b>{{ report.q28CostGate.summary.passedRiskAdjustedNet }}</b></div>
            <div class="highlight"><small>两道闸门同时通过</small><b>{{ report.q28CostGate.summary.passedBothGates }}</b></div>
          </div>
          <div class="gate-scenarios">
            <article v-for="(scenario, key) in report.q28CostGate.capitalOpportunityScenarios" :key="key">
              <small>{{ key }} 年化 · {{ rawBps(scenario.capitalOpportunityBpsAtHoldingHours) }}</small>
              <b>预期 {{ scenario.passedExpectedNet }} · 安全 {{ scenario.passedRiskAdjustedNet }} · 双门槛 {{ scenario.passedBothGates }}</b>
              <span>评估 {{ scenario.evaluated }} 个候选；当前 5% 为主对照</span>
            </article>
          </div>
          <div class="split gate">
            <div class="scroll" tabindex="0" aria-label="交易前经济净期望闸门结果">
              <table>
                <thead><tr><th>序</th><th>产品 / 方向</th><th>触发</th><th>毛收益</th><th>预期净额</th><th>安全净额</th><th>误差 / 尾部</th><th>闸门</th><th>原因</th></tr></thead>
                <tbody>
                  <tr v-for="evaluation in report.q28CostGate.evaluations" :key="evaluation.instance" :class="{ chosen: selectedEvaluation.instance === evaluation.instance }">
                    <td>{{ evaluation.rank }}</td>
                    <th scope="row"><button type="button" :aria-pressed="selectedEvaluation.instance === evaluation.instance" @click="choice = evaluation.instance">{{ evaluation.symbol }} · {{ direction(evaluation.side) }}</button></th>
                    <td>{{ evaluation.triggered ? '是' : '否' }}</td>
                    <td :class="tone(evaluation.grossReturnBps)">{{ bps(evaluation.grossReturnBps) }}</td>
                    <td :class="tone(evaluation.expectedNetBps)">{{ bps(evaluation.expectedNetBps) }}</td>
                    <td :class="tone(evaluation.riskAdjustedNetBps)"><b>{{ bps(evaluation.riskAdjustedNetBps) }}</b></td>
                    <td>{{ rawBps(evaluation.uncertaintyBps) }} / {{ rawBps(evaluation.tailReserveBps) }}</td>
                    <td><span :class="evaluation.pass ? 'ok' : 'bad'">{{ evaluation.pass ? '通过' : '拒绝' }}</span></td>
                    <td class="reason-cell">{{ evaluation.reasons.map(reasonName).join('；') || '研究门槛通过' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <aside aria-live="polite">
              <h4>{{ selectedEvaluation.symbol }} · {{ direction(selectedEvaluation.side) }} 成本分解</h4>
              <template v-if="selectedEvaluation.componentsBps">
                <dl class="ledger">
                  <dt>预期毛收益</dt><dd :class="tone(selectedEvaluation.grossReturnBps)">{{ bps(selectedEvaluation.grossReturnBps) }}</dd>
                  <dt>佣金 / 价差 / 滑点</dt><dd>{{ amount(selectedEvaluation.componentsBps.commission, 1) }} / {{ amount(selectedEvaluation.componentsBps.spread, 1) }} / {{ amount(selectedEvaluation.componentsBps.slippage, 1) }} bp</dd>
                  <dt>预计资金费</dt><dd :class="tone(selectedEvaluation.componentsBps.funding)">{{ amount(selectedEvaluation.componentsBps.funding, 2) }} bp</dd>
                  <dt>失败损耗 / 机会成本</dt><dd>{{ amount(selectedEvaluation.componentsBps.failure, 2) }} / {{ amount(selectedEvaluation.componentsBps.capitalOpportunity, 2) }} bp</dd>
                  <dt>预期净额</dt><dd :class="tone(selectedEvaluation.expectedNetBps)">{{ bps(selectedEvaluation.expectedNetBps) }} · {{ amount(selectedEvaluation.expectedNetUsdt, 3) }} USDT</dd>
                  <dt>估计误差 / 尾部准备</dt><dd>{{ amount(selectedEvaluation.componentsBps.uncertainty, 2) }} / {{ amount(selectedEvaluation.componentsBps.tailReserve, 2) }} bp</dd>
                  <dt>安全净额</dt><dd :class="tone(selectedEvaluation.riskAdjustedNetBps)"><b>{{ bps(selectedEvaluation.riskAdjustedNetBps) }}</b> · {{ amount(selectedEvaluation.riskAdjustedNetUsdt, 3) }} USDT</dd>
                </dl>
              </template>
              <p v-else class="missing-box">训练观测不足，本轮不计算预期净额、安全净额和成本拆分，不用零值伪造可交易结果。</p>
              <h5>持有期资金机会成本情景</h5>
              <dl class="scenario-gates">
                <div v-for="(scenario, key) in selectedEvaluation.capitalOpportunityScenarios" :key="key">
                  <dt>{{ key }}</dt><dd>{{ bps(scenario.expectedNetBps) }} / {{ bps(scenario.riskAdjustedNetBps) }}</dd>
                </div>
              </dl>
              <p>预期净额减去了往返手续费、价差、滑点、预计资金费、执行失败损耗与资本机会成本；安全净额再扣除估计误差和正尾部损失准备。无法覆盖时拒绝交易，AI 置信度不能替代。</p>
            </aside>
          </div>
        </div>
      </section>

      <section class="panel block" aria-label="Q26、Q29 至 Q30 资金费、因子与跨市场检验">
        <div class="section-head">
          <div>
            <span class="q">Q26 · Q29–Q30</span>
            <h3>资金费增量、因子库与跨市场检验</h3>
          </div>
          <div class="chips"><span>固定 {{ report.q29Factors.hypothesisCount }} 个假设</span><span>缺失数据显式标记 X</span></div>
        </div>

        <div class="funding-block">
          <div class="subhead">
            <div><span class="q">Q26</span><h4>资金费从独立账户转为四产品增量因子</h4></div>
            <span class="note">不执行原十币池六腿组合 · 不自动晋级</span>
          </div>
          <div class="support-row">
            <div><small>7 日基准显示成本后增量</small><b>{{ report.q26Funding.summary.supported7d.join(' · ') || '无' }}</b></div>
            <div><small>28 日对照显示成本后增量</small><b>{{ report.q26Funding.summary.supported28d.join(' · ') || '无' }}</b></div>
            <div><small>晋级结论</small><b>{{ report.q26Funding.summary.promotion ? '待审批' : '不晋级' }}</b></div>
          </div>
          <p>{{ report.q26Funding.factorDirection }} · {{ report.q26Funding.signalTiming }} · {{ report.q26Funding.target }}</p>
          <div class="split funding">
            <div class="scroll" tabindex="0" aria-label="四个市场的资金费增量结果">
              <table>
                <thead><tr><th>市场</th><th>仅价格趋势验证净额</th><th>7 日组合验证净额</th><th>7 日验证增量</th><th>28 日组合验证净额</th><th>28 日验证增量</th><th>28 − 7 增量</th></tr></thead>
                <tbody>
                  <tr v-for="(product, symbol) in report.q26Funding.products" :key="symbol" :class="{ chosen: selectedFunding.symbol === symbol }">
                    <th scope="row"><button type="button" :aria-pressed="selectedFunding.symbol === symbol" @click="fundingChoice = symbol">{{ symbol }} · {{ names[symbol] }}</button></th>
                    <td :class="tone(product.baselinePriceTrend.test.netUsdtAtRisk1)">{{ signedAmount(product.baselinePriceTrend.test.netUsdtAtRisk1) }}</td>
                    <td :class="tone(product.lookback7d.combinedWithPriceTrend.test.netUsdtAtRisk1)">{{ signedAmount(product.lookback7d.combinedWithPriceTrend.test.netUsdtAtRisk1) }}</td>
                    <td :class="tone(product.lookback7d.incrementalOverBaseline.test)">{{ signedAmount(product.lookback7d.incrementalOverBaseline.test) }}</td>
                    <td :class="tone(product.lookback28d.combinedWithPriceTrend.test.netUsdtAtRisk1)">{{ signedAmount(product.lookback28d.combinedWithPriceTrend.test.netUsdtAtRisk1) }}</td>
                    <td :class="tone(product.lookback28d.incrementalOverBaseline.test)">{{ signedAmount(product.lookback28d.incrementalOverBaseline.test) }}</td>
                    <td :class="tone(product.comparison.incremental28Minus7TestUsdt)">{{ signedAmount(product.comparison.incremental28Minus7TestUsdt) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <aside aria-live="polite">
              <h4>{{ selectedFunding.symbol }} · 资金费因子明细</h4>
              <p>验证段更优窗口：{{ selectedFunding.comparison.betterOnTest }} · 28 日减 7 日增量（训练 / 验证）{{ signedAmount(selectedFunding.comparison.incremental28Minus7TrainUsdt) }} / {{ signedAmount(selectedFunding.comparison.incremental28Minus7TestUsdt) }} USDT</p>
              <div v-for="item in [{ key: 'lookback7d', label: '7 日基准' }, { key: 'lookback28d', label: '28 日对照' }]" :key="item.key" class="funding-detail">
                <div><b>{{ item.label }}</b><span :class="gradeClass(selectedFunding[item.key].status)">{{ selectedFunding[item.key].status }} · {{ gradeNames[selectedFunding[item.key].status] }}</span></div>
                <p>{{ selectedFunding[item.key].verdict }}</p>
                <dl>
                  <dt>验证增量 · USDT</dt><dd :class="tone(selectedFunding[item.key].incrementalOverBaseline.test)">{{ signedAmount(selectedFunding[item.key].incrementalOverBaseline.test) }}</dd>
                  <dt>训练增量 · USDT</dt><dd :class="tone(selectedFunding[item.key].incrementalOverBaseline.train)">{{ signedAmount(selectedFunding[item.key].incrementalOverBaseline.train) }}</dd>
                  <dt>验证组合净额 · bp</dt><dd :class="tone(selectedFunding[item.key].combinedWithPriceTrend.test.netBps)">{{ bps(selectedFunding[item.key].combinedWithPriceTrend.test.netBps) }}</dd>
                  <dt>训练 / 验证 Spearman IC</dt><dd>{{ amount(selectedFunding[item.key].ic.train.spearman, 3) }} / {{ amount(selectedFunding[item.key].ic.test.spearman, 3) }}</dd>
                </dl>
              </div>
            </aside>
          </div>
        </div>

        <div class="factor-block">
          <div class="subhead">
            <div><span class="q">Q29</span><h4>固定假设因子登记与搜索约束</h4></div>
            <span class="note">{{ report.q29Factors.searchProtocol }}</span>
          </div>
          <p class="scope-note">相关性仅使用训练段；成本贡献按每信号 1 USDT 风险代理在合约手数取整前汇总，仅用于因子比较。权威美股节假日表缺失，规则推导假日按 X 从统计中剔除。</p>
          <div class="factor-status-grid">
            <div><small>注册假设 / 实际试验</small><b>{{ report.q29Factors.registeredTrialCount }} / {{ report.q29Factors.trialCount }}</b><span>单假设 {{ report.q29Factors.searchBudget.trialsPerHypothesis }} 次 · 剩余自适应 {{ report.q29Factors.searchBudget.remainingAdaptiveHypotheses }}</span></div>
            <div><small>已检验因子</small><b>{{ report.q29Factors.availableCount }}</b><span>C {{ report.q29Factors.gradeCounts.C ?? 0 }} · D {{ report.q29Factors.gradeCounts.D ?? 0 }} · 评估前冻结</span></div>
            <div class="missing"><small>因子缺失 X</small><b>{{ report.q29Factors.missingCount }}</b><span>{{ report.q29Factors.missingData.join(' · ') }}</span></div>
            <div><small>固定基线 / 自适应搜索</small><b>{{ boolName(report.q29Factors.fixedBaselineRetained) }} / {{ boolName(report.q29Factors.adaptiveSearchUsed) }}</b><span>禁止换名重试和无限调参</span></div>
          </div>
          <div class="audit-strip">
            <div><small>多项检验校正</small><b>{{ report.q29Factors.multiplicity.method }} · α {{ report.q29Factors.multiplicity.alpha }}</b><span>家族 {{ report.q29Factors.multiplicity.familySize }} · 检验 {{ report.q29Factors.multiplicity.testedCount }} · 缺失保留 p=1；训练显著 {{ report.q29Factors.multiplicity.trainSignificant.length }} · 验证显著 {{ report.q29Factors.multiplicity.testSignificant.length }} · 两段同时显著 {{ report.q29Factors.multiplicity.significantInBothPeriods.length }}</span></div>
            <div><small>相关与成本口径</small><b>{{ report.q29Factors.correlationBasis }} · {{ report.q29Factors.costContributionBasis.split(';')[0] }}</b><span>{{ report.q29Factors.costContributionBasis }}</span></div>
            <div class="missing"><small>节假日数据状态 {{ report.q29Factors.holidayDataStatus }}</small><b>无权威日历</b><span>{{ report.q29Factors.holidayTreatment }}</span></div>
          </div>
          <div class="filter-row" aria-label="因子筛选">
            <button v-for="filter in factorFilters" :key="filter.id" type="button"
                    :aria-pressed="factorFilter === filter.id"
                    @click="factorFilter = filter.id; factorChoice = null">
              {{ filter.label }} <small>{{ filter.count }}</small>
            </button>
          </div>
          <div class="split factors">
            <div class="scroll" tabindex="0" aria-label="因子登记表">
              <table>
                <thead><tr><th>因子</th><th>类别</th><th>等级</th><th>验证 Pearson / Spearman</th><th>验证成本后净额</th><th>半衰期</th><th>最大相关</th><th>结论</th></tr></thead>
                <tbody>
                  <tr v-for="factor in filteredFactors" :key="factor.id" :class="{ chosen: selectedFactor?.id === factor.id }">
                    <th scope="row"><button type="button" :aria-pressed="selectedFactor?.id === factor.id" @click="factorChoice = factor.id">{{ factor.name }}</button></th>
                    <td>{{ categoryNames[factor.category] ?? factor.category }}</td>
                    <td><span :class="gradeClass(factor.grade)">{{ factor.grade }}</span></td>
                    <template v-if="factor.available">
                      <td>{{ amount(factor.ic.test.pearson, 3) }} / {{ amount(factor.ic.test.spearman, 3) }}</td>
                      <td :class="tone(factor.costContribution.test.netUsdtAtRisk1)">{{ signedAmount(factor.costContribution.test.netUsdtAtRisk1) }}</td>
                      <td>{{ factor.decay.halfLifeBars == null ? '未衰减' : factor.decay.halfLifeBars + ' 根' }}</td>
                      <td>{{ amount(factor.correlation.maxAbs, 2) }}</td>
                      <td>{{ factor.verdict ?? (factor.grade === 'D' ? '成本后无优势，暂停研究' : '证据不足，限制投入') }}</td>
                    </template>
                    <template v-else>
                      <td colspan="4" class="missing-cell">X · {{ factor.missingReason }}（缺失 {{ factor.missingRows }} 行）</td>
                      <td>等待补数</td>
                    </template>
                  </tr>
                </tbody>
              </table>
            </div>
            <aside v-if="selectedFactor" aria-live="polite">
              <h4>{{ selectedFactor.name }} <small>{{ selectedFactor.id }}</small></h4>
              <p>{{ selectedFactor.mechanism }}</p>
              <dl class="ledger">
                <dt>公式</dt><dd><code>{{ selectedFactor.formula }}</code></dd>
                <dt>适用品种</dt><dd>{{ selectedFactor.applicability.join(' / ') }}</dd>
                <dt>所需数据</dt><dd>{{ selectedFactor.requiredData.join('、') }}</dd>
                <dt>来源</dt><dd>{{ selectedFactor.source }}</dd>
              </dl>
              <template v-if="selectedFactor.available">
                <dl class="ledger">
                  <dt>训练 / 验证 Pearson</dt><dd>{{ amount(selectedFactor.ic.train.pearson, 3) }} / {{ amount(selectedFactor.ic.test.pearson, 3) }}</dd>
                  <dt>训练 / 验证 Spearman</dt><dd>{{ amount(selectedFactor.ic.train.spearman, 3) }} / {{ amount(selectedFactor.ic.test.spearman, 3) }}</dd>
                  <dt>成本后净额 / 交易数</dt><dd :class="tone(selectedFactor.costContribution.test.netUsdtAtRisk1)">{{ signedAmount(selectedFactor.costContribution.test.netUsdtAtRisk1) }} · {{ selectedFactor.costContribution.test.trades }} 笔</dd>
                  <dt>同号持续 / 半衰期</dt><dd>{{ selectedFactor.decay.sameSignThroughBars }} 根 / {{ selectedFactor.decay.halfLifeBars == null ? '未衰减' : selectedFactor.decay.halfLifeBars + ' 根' }}</dd>
                  <dt>最强相关</dt><dd>{{ selectedFactor.correlation.strongest.map(item => `${item.id} ${amount(item.spearman, 2)}`).join('；') }}</dd>
                  <dt>Holm 训练 · raw / 调整后</dt><dd>{{ amount(selectedFactor.multipleTesting.train.rawPValue, 3) }} / {{ amount(selectedFactor.multipleTesting.train.holmAdjustedPValue, 3) }} · {{ selectedFactor.multipleTesting.train.significant ? '显著' : '不显著' }}</dd>
                  <dt>Holm 验证 · raw / 调整后</dt><dd>{{ amount(selectedFactor.multipleTesting.test.rawPValue, 3) }} / {{ amount(selectedFactor.multipleTesting.test.holmAdjustedPValue, 3) }} · {{ selectedFactor.multipleTesting.test.significant ? '显著' : '不显著' }}</dd>
                  <dt>两段同时显著</dt><dd>{{ boolName(selectedFactor.multipleTesting.significantInBothAfterHolm) }}</dd>
                </dl>
                <p v-if="selectedFactor.holidayDataStatus" class="missing-box">节假日状态 {{ selectedFactor.holidayDataStatus }}：{{ selectedFactor.holidayTreatment }}。缺少权威日历，不能把剔除日视作完整成交样本。</p>
              </template>
              <p v-else class="missing-box">X · 数据不足：{{ selectedFactor.missingReason }} 缺失 {{ selectedFactor.missingRows }} 行，需要 <template v-for="(need, index) in selectedFactor.requiredData" :key="need">{{ index ? '、' : '' }}{{ need }}</template>。保留假设，补齐后再验证，不把缺失记为亏损或优势。</p>
            </aside>
          </div>
        </div>

        <div class="cross-block">
          <div class="subhead">
            <div><span class="q">Q30</span><h4>四市场联动与描述性检验</h4></div>
            <span class="note">仅作机制诊断 · 不构成交易信号或晋级</span>
          </div>
          <div class="gap-grid">
            <article v-for="gap in report.q30CrossMarket.unavailable" :key="gap.id">
              <div><span class="grade x">X</span><b>{{ gap.id }}</b></div>
              <p>{{ gap.reason }}</p>
              <small>需要：{{ gap.requiredData.join('、') }}</small>
            </article>
          </div>
          <div class="cross-grid">
            <article class="lead-lag">
              <div class="card-head">
                <div><small>15m 领先滞后</small><h4>{{ selectedLead.label }}</h4></div>
                <div class="segmented">
                  <button v-for="item in [{ key: 'btcLeadsQqq', label: 'BTC → QQQ' }, { key: 'qqqLeadsBtc', label: 'QQQ → BTC' }]" :key="item.key" type="button"
                          :aria-pressed="leadChoice === item.key" @click="leadChoice = item.key">{{ item.label }}</button>
                </div>
              </div>
              <p>训练最优滞后 {{ selectedLead.bestTrainLagBars }} 根（{{ range(selectedLead).best.lagMinutes }} 分钟）· 训练 Spearman {{ amount(selectedLead.trainBestIC, 3) }} · 验证 {{ amount(selectedLead.testAtBestLagIC, 3) }} · 同号 {{ boolName(selectedLead.testSameSignAsTrain, '是', '否') }}</p>
              <p>{{ selectedLead.selectionBasis }}。</p>
              <table>
                <thead><tr><th>滞后</th><th>训练 Spearman</th><th>验证 Spearman</th><th>验证 n</th></tr></thead>
                <tbody>
                  <tr v-for="lag in selectedLead.lags" :key="lag.lagBars" :class="{ chosen: lag.lagBars === selectedLead.bestTrainLagBars }">
                    <th scope="row">{{ lag.lagMinutes }} 分钟</th>
                    <td>{{ amount(lag.train.spearman, 3) }}</td><td>{{ amount(lag.test.spearman, 3) }}</td><td>{{ lag.test.n }}</td>
                  </tr>
                </tbody>
              </table>
            </article>
            <article>
              <small>黄金与风险资产状态相关 · 4H</small>
              <h4>风险偏好开关下的黄金相关性</h4>
              <p>{{ report.q30CrossMarket.goldRiskCorrelation.stateRule }} · 风险资产篮子 {{ report.q30CrossMarket.goldRiskCorrelation.riskAssetBasket.join(' / ') }}</p>
              <div class="mini-pair">
                <div v-for="state in ['riskOn', 'riskOff']" :key="state">
                  <b>{{ state }}</b>
                  <span>训练 {{ amount(report.q30CrossMarket.goldRiskCorrelation.states[state].train.spearman, 3) }}</span>
                  <span>验证 {{ amount(report.q30CrossMarket.goldRiskCorrelation.states[state].test.spearman, 3) }}</span>
                </div>
              </div>
            </article>
            <article>
              <small>美股开盘对 BTC 波动 · 15m</small>
              <h4>窗口 {{ report.q30CrossMarket.usOpenBtcVolatility.openWindowEastern }}</h4>
              <p>{{ report.q30CrossMarket.usOpenBtcVolatility.openWindowUtc }} · {{ report.q30CrossMarket.usOpenBtcVolatility.timezoneBasis }}。</p>
              <div class="ratio-list">
                <div><span>训练均值倍数</span><b>{{ amount(report.q30CrossMarket.usOpenBtcVolatility.ratios.train.meanRatio, 2) }}×</b></div>
                <div><span>验证均值倍数</span><b>{{ amount(report.q30CrossMarket.usOpenBtcVolatility.ratios.test.meanRatio, 2) }}×</b></div>
                <div><span>训练中位倍数</span><b>{{ amount(report.q30CrossMarket.usOpenBtcVolatility.ratios.train.medianRatio, 2) }}×</b></div>
                <div><span>验证中位倍数</span><b>{{ amount(report.q30CrossMarket.usOpenBtcVolatility.ratios.test.medianRatio, 2) }}×</b></div>
              </div>
              <p>夏令时已处理 · 两段均值与中位均更高：{{ boolName(report.q30CrossMarket.usOpenBtcVolatility.consistentHigherOpenVolatility) }}。{{ report.q30CrossMarket.usOpenBtcVolatility.sessionTimezoneWarning }}。</p>
              <p class="missing-box">节假日状态 {{ report.q30CrossMarket.usOpenBtcVolatility.holidayDataStatus }} · 无权威日历：{{ report.q30CrossMarket.usOpenBtcVolatility.holidayTreatment }}；缺失 {{ report.q30CrossMarket.usOpenBtcVolatility.missingHolidayBars }} 根（{{ report.q30CrossMarket.usOpenBtcVolatility.missingHolidayDates.join('、') }}）。</p>
            </article>
            <article>
              <small>QQQ 与 SPY 相对强弱 · 4H</small>
              <h4>{{ report.q30CrossMarket.qqqSpyRelativeStrength.factor }}</h4>
              <dl class="ledger compact-ledger">
                <dt>训练 / 验证收益相关</dt><dd>{{ amount(report.q30CrossMarket.qqqSpyRelativeStrength.returnCorrelation.train.spearman, 3) }} / {{ amount(report.q30CrossMarket.qqqSpyRelativeStrength.returnCorrelation.test.spearman, 3) }}</dd>
                <dt>验证 Spearman IC</dt><dd>{{ amount(report.q30CrossMarket.qqqSpyRelativeStrength.ic.test.spearman, 3) }}</dd>
                <dt>每腿 70 USDT 验证成本后净额</dt><dd :class="tone(report.q30CrossMarket.qqqSpyRelativeStrength.performanceAt70UsdtPerLeg.test.netUsdtAt70PerLeg)">{{ signedAmount(report.q30CrossMarket.qqqSpyRelativeStrength.performanceAt70UsdtPerLeg.test.netUsdtAt70PerLeg) }} USDT</dd>
              </dl>
              <p>目标：{{ report.q30CrossMarket.qqqSpyRelativeStrength.target }}。{{ report.q30CrossMarket.qqqSpyRelativeStrength.sampling }}。共同风险高且成本后为负，不进入主策略。</p>
            </article>
          </div>
          <div class="scroll" tabindex="0" aria-label="周末与工作日成交活跃度">
            <table>
              <thead><tr><th>市场</th><th>周末 / 工作日成交中位数倍数</th><th>训练零成交 K 线</th><th>验证零成交 K 线</th><th>解释边界</th></tr></thead>
              <tbody>
                <tr v-for="(item, symbol) in report.q30CrossMarket.weekendActivity" :key="symbol">
                  <th scope="row">{{ symbol }} · {{ names[symbol] }}</th>
                  <td>训练 {{ amount(item.medianRatioWeekendToWeekday.train, 2) }}× · 验证 {{ amount(item.medianRatioWeekendToWeekday.test, 2) }}×</td>
                  <td>{{ item.zeroVolumeBars.weekend }} / 周末 · {{ item.zeroVolumeBars.weekday }} / 工作日</td>
                  <td colspan="2">时区 {{ item.timezone }}；周末活跃度下降不等同于连续报价或现货开市</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </section>

      <section class="panel block" aria-label="Q31 至 Q32 AI 六阶段门禁与确定性规则">
        <div class="section-head">
          <div>
            <span class="q">Q31–Q32</span>
            <h3>AI 六阶段门禁与无 AI 不变量</h3>
          </div>
          <div class="chips"><span>AI 只供观察</span><span>规则与风控独立运行</span></div>
        </div>
        <div class="ai-layout">
          <div>
            <div class="subhead">
              <div><span class="q">Q31</span><h4>自主量化研究六阶段</h4></div>
              <span class="note">当前仅为 scaffold 与接口契约 · 未运行任何阶段处理器</span>
            </div>
            <div class="pipeline">
              <article v-for="(stage, index) in report.aiResearch.pipeline.stages" :key="stage">
                <span>{{ index + 1 }}</span>
                <b>{{ stageMeta[stage]?.title ?? stage }}</b>
                <p>{{ stageMeta[stage]?.note ?? '受控研究阶段。' }}</p>
                <code>{{ stage }}</code>
              </article>
            </div>
            <p class="invariant">阶段固定为 AI 提案 → 规则检查 → 隔离回测 → 样本外验证 → 反方审计 → 模拟盘候选；跳过、乱序或失败均拒绝。当前未捆绑 AI provider、隔离回测、独立样本外、反方或模拟盘运行器，没有执行证据，最高也只到模拟盘候选。</p>
          </div>
          <aside class="ai-state">
            <h4>本轮 AI 实际状态</h4>
            <span class="state-pill">仅 scaffold 契约 · 无执行证据</span>
            <dl class="ledger">
              <dt>状态 / 运行模式</dt><dd>{{ report.aiResearch.status }} / {{ report.aiResearch.mode }}</dd>
              <dt>接口契约 / 执行可用</dt><dd>{{ boolName(report.aiResearch.proposalPipelineContractPresent, '已定义', '缺失') }} / {{ boolName(report.aiResearch.proposalPipelineAvailable, '可用', '未就绪') }}</dd>
              <dt>执行证据 / 实际调用</dt><dd>{{ boolName(report.aiResearch.executionEvidence, '已有', '无') }} / {{ report.aiResearch.calls }} 次</dd>
              <dt>Provider / 提案数量</dt><dd>{{ boolName(report.aiResearch.providerConfigured, '已配置', '未配置') }} / {{ report.aiResearch.proposals.length }}</dd>
              <dt>建议独立 / 不可改决定</dt><dd>{{ boolName(report.aiResearch.advisoryOnly, '是', '否') }} / {{ boolName(report.aiResearch.advisoryCannotMutateDecision, '是', '否') }}</dd>
              <dt>允许执行 / 改风控 / 批实盘</dt><dd>否 / 否 / 否</dd>
            </dl>
            <p>{{ report.aiResearch.note }}</p>
            <p>评估 {{ report.aiResearch.proposalPipelineAssessment }} · 来源 {{ report.aiResearch.source }} · schema {{ report.aiResearch.pipeline.proposalSchemaVersion }} → {{ report.aiResearch.pipeline.resultSchemaVersion }}</p>
          </aside>
        </div>

        <div class="deterministic-block">
          <div class="subhead">
            <div><span class="q">Q32</span><h4>采用方案 B · 确定性规则生成信号</h4></div>
            <span class="note">AI 中断时，规则计算与风险保护仍独立运行</span>
          </div>
          <div class="deterministic-top">
            <div class="decision-card">
              <small>确定性输出</small>
              <strong>{{ report.q32Deterministic.actualDecision }}</strong>
              <span>批准 {{ report.q32Deterministic.decisionCounts.approve }} · 缩减 {{ report.q32Deterministic.decisionCounts.reduce }} · 拒绝 {{ report.q32Deterministic.decisionCounts.reject }}</span>
              <span>账户持仓核验：{{ boolName(report.q32Deterministic.accountPositionsVerified, '已核验', '未核验') }} · 建议：{{ report.q32Deterministic.offlineRecommendation }}</span>
            </div>
            <div class="invariant-grid">
              <div><small>AI 必需</small><b>{{ boolName(report.q32Deterministic.aiRequired, '是', '否') }}</b></div>
              <div><small>AI 可覆盖</small><b>{{ boolName(report.q32Deterministic.aiCanOverride, '是', '否') }}</b></div>
              <div><small>失败关闭</small><b>{{ boolName(report.q32Deterministic.failClosed, '是', '否') }}</b></div>
              <div><small>执行器</small><b>{{ report.q32Deterministic.helper }}</b></div>
            </div>
          </div>
          <div class="check-grid">
            <div v-for="(enabled, key) in report.q32Deterministic.checks" :key="key">
              <span :class="enabled ? 'ok' : 'bad'">{{ enabled ? '✓' : '×' }}</span>
              <small>{{ key }}</small>
            </div>
          </div>
          <div class="scroll" tabindex="0" aria-label="确定性规则逐项决定">
            <table>
              <thead><tr><th>实例</th><th>产品 / 方向</th><th>动作</th><th>批准</th><th>理由</th></tr></thead>
              <tbody>
                <tr v-for="item in report.q32Deterministic.decisions" :key="item.instance">
                  <th scope="row"><code>{{ item.instance }}</code></th>
                  <td>{{ item.symbol }} · {{ direction(item.side) }}</td>
                  <td><span :class="item.action === 'reject' ? 'bad' : 'ok'">{{ actionName(item.action) }}</span></td>
                  <td>{{ boolName(item.approved) }}</td>
                  <td class="reason-cell">{{ item.reasons.map(reasonName).join('；') || '规则与风控批准' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </section>

      <section class="panel block operation-block" aria-label="Q33 至 Q34 运营成本与自主调度">
        <div class="section-head">
          <div>
            <span class="q">Q33–Q34</span>
            <h3>运营成本与自主调度 · 本地只读状态</h3>
          </div>
          <div class="chips"><span class="local-only">仅本地展示</span><span>不连接服务器任务</span></div>
        </div>
        <p class="local-banner">
          本页只读取本机离线报告：不调用付费 AI、不启动后台守护进程、不安装定时任务，也不写入或改变服务器任务状态。
        </p>

        <div class="cost-layer-block">
          <div class="subhead">
            <div><span class="q">Q33</span><h4>交易、资本与运营成本分层</h4></div>
            <span class="note">三层次均保留 null · 未知服务器分摊不补零</span>
          </div>
          <div class="cost-chain">
            <article>
              <small>第一层</small><b>交易净收益</b>
              <p>由统一交易账本计算成交净损益；本报告未接入当前账户交易账本。</p>
              <span>空示例 tradingNetUsdt = {{ report.ops.economics.emptyExample.tradingNetUsdt == null ? 'null' : usd(report.ops.economics.emptyExample.tradingNetUsdt) }}</span>
            </article>
            <i>−</i>
            <article>
              <small>第二层</small><b>资本机会成本</b>
              <p>{{ report.ops.economics.capitalOpportunityFormula }}；研究四档 {{ report.economics.capitalOpportunityAnnualRatesStudied.map(percent).join(' / ') }}。</p>
              <span>空示例 afterCapitalCostUsdt = {{ report.ops.economics.emptyExample.afterCapitalCostUsdt == null ? 'null' : usd(report.ops.economics.emptyExample.afterCapitalCostUsdt) }}</span>
            </article>
            <i>−</i>
            <article>
              <small>第三层</small><b>服务器与 AI 成本</b>
              <p>{{ report.ops.economics.operatingCostFormula }}；{{ report.ops.economics.serverAllocationUnknownPolicy }}。</p>
              <span>AI 估算 {{ usd(report.ops.economics.emptyExample.aiEstimatedCostUsd) }} · 服务器分摊 {{ usd(report.ops.economics.emptyExample.serverAllocationUsd) }}</span>
            </article>
            <i>=</i>
            <article class="result">
              <small>结果</small><b>项目经济收益</b>
              <p>{{ report.ops.economics.emptyExample.rule }}；当前项目经济收益保持未知。</p>
              <span>projectEconomicReturnUsdt = {{ report.ops.economics.emptyExample.projectEconomicReturnUsdt == null ? 'null' : usd(report.ops.economics.emptyExample.projectEconomicReturnUsdt) }} · 未知项 {{ report.ops.economics.emptyExample.unknowns.join(' / ') }}</span>
            </article>
          </div>
          <div class="ops-metrics">
            <div><small>AI 调用</small><b>{{ report.aiCost.calls }} 次</b></div>
            <div><small>每日预算 · 可预留</small><b>{{ usd(report.aiCost.dailyBudgetUsd) }} / {{ usd(report.ops.usageLedger.emptySummary.availableToReserveUsd) }}</b></div>
            <div><small>调用前预留 / 超支记录</small><b>{{ report.ops.usageLedger.emptySummary.activeReservations }} / {{ report.ops.usageLedger.emptySummary.budgetViolations }}</b></div>
            <div><small>已花费用</small><b>{{ usd(report.aiCost.spentUsd) }}</b></div>
            <div><small>已定价估算 / 保留</small><b>{{ usd(report.aiCost.estimatedCostUsd) }} / {{ usd(report.ops.usageLedger.emptySummary.reservedUsd) }}</b></div>
            <div><small>缓存 / 幂等命中</small><b>{{ report.aiCost.cacheHits }} / {{ report.aiCost.idempotencyHits }}</b></div>
            <div><small>服务器成本 / 分摊</small><b>{{ usd(report.aiCost.serverCostUsd) }} / {{ usd(report.ops.usageLedger.emptySummary.serverAllocationUsd) }}</b></div>
            <div><small>总成本 / 超支差额</small><b>{{ usd(report.aiCost.totalCostUsd) }} / {{ usd(report.ops.usageLedger.emptySummary.overspendDelta) }}</b></div>
          </div>
          <p>{{ report.aiCost.note }} 调用前预留最坏费用，零预算或未知价格阻止调用；实际回报超预算时记录 budgetViolation 与 overspendDelta。Token 仅在调用方上报时记录，缺失字段保持未知。</p>
          <p>本地实现 {{ report.ops.itemSummary.Q33.status }} · 来源 {{ report.aiCost.source }} · schema {{ report.aiCost.schemaVersion }}</p>
        </div>

        <div class="scheduler-block">
          <div class="subhead">
            <div><span class="q">Q34</span><h4>服务器持续自主研究 · 本地任务契约</h4></div>
            <span class="note">离线入口不启动守护进程</span>
          </div>
          <div class="scheduler-state">
            <div><small>本地调度实现</small><b>{{ boolName(report.scheduler.implemented, '已实现', '未实现') }}</b></div>
            <div><small>当前状态</small><b>{{ stateName(report.scheduler.state) }}</b></div>
            <div><small>后台守护进程</small><b>{{ boolName(report.scheduler.daemonRunning, '运行中', '未运行') }}</b></div>
            <div><small>已触碰服务器</small><b>{{ boolName(report.scheduler.serverTouched, '是', '否') }}</b></div>
            <div><small>本次写入状态</small><b>{{ boolName(report.scheduler.thisRunPersistedState, '是', '否') }}</b></div>
            <div><small>任务数 / 单次上限</small><b>{{ report.scheduler.jobs.length }} / {{ report.scheduler.defaultMaxJobs }}</b></div>
            <div><small>最近运行</small><b>{{ stamp(report.scheduler.lastRunAt) }}</b></div>
            <div><small>下次运行</small><b>{{ stamp(report.scheduler.nextRunAt) }}</b></div>
          </div>
          <p class="local-banner compact">{{ report.scheduler.note }}</p>
          <div class="capability-grid scheduler-contract">
            <span>计算预算 {{ compact(report.scheduler.defaultComputeBudget) }} 单位</span>
            <span>任务 ID 确定 / 去重</span>
            <span>默认 dry-run：{{ boolName(report.ops.scheduler.defaultDryRun) }}</span>
            <span>本地计划：{{ report.ops.scheduler.localPlanStatus }}</span>
            <span>本地计划不消耗去重：{{ boolName(report.ops.scheduler.localPlanConsumesDedupe) }}</span>
            <span>跨日延迟追补 / 持久化</span>
            <span>暂停恢复仅在成功后清除</span>
            <span>数据不足暂停关联任务</span>
            <span>补齐后恢复</span>
            <span>停止日期 {{ report.scheduler.stopDate }}</span>
          </div>
          <div class="schedule-grid">
            <article v-for="job in report.scheduler.jobs" :key="job.jobKey" :class="{ realtime: job.cadence === 'realtime' }">
              <small>{{ job.cadence }} · {{ cadenceName(job.cadence) }}</small>
              <b>{{ jobName(job) }}</b>
              <span>优先级 {{ job.priority }} · {{ compact(job.computeUnits) }} 计算单位</span>
              <code>{{ job.jobKey }}</code>
              <span>依赖 {{ job.requires.join(' · ') }}</span>
            </article>
          </div>
          <p>任务 ID 格式 {{ report.scheduler.taskIdFormat }} · 状态路径 {{ report.scheduler.statePath }}（本次未创建） · 示例 {{ report.scheduler.exampleStatePath }}。{{ report.ops.scheduler.exampleStateExecutionMode }}；{{ report.ops.scheduler.missingExternalHandlerPolicy }}。服务器独立运行仍需后续部署授权。</p>
        </div>
      </section>

      <section class="panel block">
        <details>
          <summary>数据覆盖、成本口径、限制与原始指纹</summary>
          <p>报告指纹 {{ report.id }} · manifest {{ report.manifest }} · schema {{ report.schemaVersion }}</p>
          <p>数据源 {{ report.data.source }} · base SHA-256 {{ report.data.baseSha256 }} · frames SHA-256 {{ report.data.framesSha256 }} · file SHA-256 {{ report.data.framesFileSha256 }}</p>
          <div class="scroll" tabindex="0" aria-label="样本周期覆盖">
            <table>
              <thead><tr><th>周期</th><th>K 线数量</th><th>开始</th><th>结束</th><th>SHA-256</th></tr></thead>
              <tbody>
                <tr v-for="frame in frames" :key="frame">
                  <th scope="row">{{ frame }}</th><td>{{ report.data.periods[frame].count }}</td>
                  <td>{{ stamp(report.data.periods[frame].start) }}</td><td>{{ stamp(report.data.periods[frame].end) }}</td>
                  <td><code>{{ report.data.periods[frame].sha256.slice(0, 16) }}…</code></td>
                </tr>
              </tbody>
            </table>
          </div>
          <h4>研究限制</h4>
          <ul>
            <li v-for="note in report.limitations" :key="note">{{ note }}</li>
          </ul>
          <h4>数据说明</h4>
          <ul>
            <li v-for="note in report.data.limitations" :key="note">{{ note }}</li>
          </ul>
          <h4>本机运营模块</h4>
          <ul>
            <li v-for="(item, key) in report.ops.itemSummary" :key="key">{{ key }} · {{ item.status }} · {{ item.entrypoint }} — {{ item.proof }}</li>
            <li v-for="note in report.ops.limitations" :key="note">{{ note }}</li>
          </ul>
          <p>成本模型说明：{{ report.economics.costModel.provenance }} 所有收益、风险、费用和调度状态均为研究证据或本地契约，不是未来盈利、最大损失或实盘执行承诺。</p>
        </details>
      </section>
    </template>
  </section>
</template>

<style scoped>
.round-three{display:grid;grid-template-columns:minmax(0,1fr);gap:16px;container-type:inline-size;color:var(--ink);font-size:13px;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
header,.section-head,.subhead,.card-head,.filter-row,.chips,nav{display:flex;align-items:center;flex-wrap:wrap;gap:8px 12px}
header{align-items:center}h2,h3,h4,h5,p,dl,dd,ul{margin:0}
h2{font-size:20px}h2 small,h3 small,h4 small{color:var(--muted);font-weight:400}
h3{font-size:16px}h4{font-size:14px}h5{margin:10px 0 6px;font-size:12px;color:var(--muted);font-weight:600}
p,small,dt{font-size:12px;line-height:1.7;color:var(--muted);font-weight:400}
p{margin-top:6px}.stamp{margin-left:auto}
.badge{padding:4px 8px;border-radius:4px;background:var(--accent-soft);color:var(--accent)}
.block{padding:16px 20px}.lead{max-width:1050px}
.section-head{justify-content:space-between;margin-bottom:12px}
.section-head>div:first-child{display:grid;gap:2px}.section-head h3{margin:0}
.q{color:var(--accent);font:600 11px/1.4 var(--mono);letter-spacing:.2px}
.chips{gap:6px}.chips>span{padding:4px 8px;border:1px solid var(--line);border-radius:999px;background:var(--paper);color:var(--muted);font-size:11px}
.chips .local-only{border-color:color-mix(in srgb,var(--warning) 35%,var(--line));background:color-mix(in srgb,var(--warning) 8%,var(--surface));color:var(--warning);font-weight:600}
.note{max-width:65%;text-align:right}
.console{display:grid;grid-template-columns:minmax(160px,.8fr) minmax(280px,1.45fr) minmax(390px,1.6fr);gap:16px 26px;padding:18px 20px;background:var(--console);border-radius:7px;color:var(--surface);--muted:var(--console-muted)}
.console small,.console p{color:var(--console-muted)}.console-lead,.console-decision{display:grid;align-content:start;gap:4px}
.console-lead strong{font:600 27px/1.1 var(--mono);color:var(--price-display)}.console-lead em,.metric-grid em{font-style:normal;font-size:12px;font-weight:500}
.console-lead>span{font-size:12px;color:var(--console-muted)}
.console-decision h3{font-size:17px;line-height:1.45}.console-decision p{margin:0}
.console-metrics{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px 16px}
.console-metrics>div{padding-left:11px;border-left:1px solid var(--console-rule)}.console-metrics dd{color:var(--surface);font-weight:600}
.console-metrics dd small{font-size:11px}.console-metrics .gain{color:var(--console-up)}.console-metrics .loss{color:var(--console-down)}
.console-foot{grid-column:1/-1;display:flex;flex-wrap:wrap;gap:6px 14px;padding-top:10px;margin:0;border-top:1px solid var(--console-rule)}
.console-foot span{font:11px/1.4 var(--mono)}
.boundary-banner{display:grid;grid-template-columns:minmax(0,1.2fr) minmax(260px,.8fr);gap:8px 16px;padding:13px 16px;border:1px solid color-mix(in srgb,var(--warning) 35%,var(--line));border-left:4px solid var(--warning);border-radius:7px;background:color-mix(in srgb,var(--warning) 7%,var(--surface))}
.boundary-banner>div:first-child{display:flex;align-items:center;gap:9px}.boundary-banner strong{font-size:14px}.boundary-banner p{margin:0;align-self:center}
.boundary-banner .capability-grid{grid-column:1/-1}.boundary-banner .capability-grid span{background:var(--surface);color:var(--warning);border:1px solid color-mix(in srgb,var(--warning) 22%,var(--line))}
.scope-note{padding:7px 10px;border-left:3px solid var(--line-strong);background:var(--paper);color:var(--muted);border-radius:0 4px 4px 0}
.metric-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px;margin-top:14px}
.metric-grid article,.verdict-grid article,.gap-grid article,.cross-grid article,.pipeline article,.cost-chain article{background:var(--paper);border-radius:6px;padding:12px}
.metric-grid article,.cost-chain article{display:grid;gap:3px;border-top:3px solid var(--accent)}
.metric-grid strong{font-size:18px}.metric-grid article:first-child strong{color:var(--accent)}
.metric-grid span{color:var(--muted);font-size:11px;line-height:1.55}
.split{display:grid;grid-template-columns:minmax(0,1fr) minmax(310px,30%);gap:16px;align-items:start;margin-top:14px}
.sizing,.funding,.factors{margin-top:12px}.subhead{justify-content:space-between;margin:16px 0 8px;padding-top:14px;border-top:1px solid var(--line)}
.subhead>div:first-child{display:flex;align-items:baseline;gap:7px}.subhead h4{margin:0}
.scroll{overflow-x:auto;max-width:100%;min-width:0}
table{width:100%;border-collapse:collapse;font-size:12px;white-space:nowrap;text-align:right}
th,td{padding:9px 7px;border-bottom:1px solid var(--line)}
th{font-weight:500}thead th{color:var(--muted)}
th:first-child{text-align:left}tbody th{text-align:left;max-width:160px;white-space:normal}
tbody th button,.funding button,.opportunity button{display:block;width:100%;padding:0;border:0;background:none;color:var(--accent);font:inherit;text-align:left;cursor:pointer}
tbody th button:hover,.funding button:hover,.opportunity button:hover{text-decoration:underline}
.chosen,.chosen th{background:var(--accent-soft)}
aside{background:var(--paper);border-radius:6px;padding:13px;align-self:start}
aside p{margin-top:5px}.ledger{display:grid;grid-template-columns:auto 1fr;gap:5px;margin:9px 0;padding:9px 0;border-block:1px solid var(--line-strong)}
.ledger dd{text-align:right}.ledger code{white-space:normal}
.scenario-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px}
.scenario-grid>div{display:grid;gap:2px;padding:8px 5px;text-align:center;background:var(--surface);border:1px solid transparent;border-radius:4px}
.scenario-grid .main{border-color:var(--accent);box-shadow:inset 0 0 0 1px var(--accent)}
.scenario-grid b{font-size:13px}.scenario-grid span{font-size:10px;color:var(--muted)}
.portfolio-block,.opportunity-block,.timeframe-block,.cost-gate-block,.funding-block,.factor-block,.cross-block,.deterministic-block,.cost-layer-block,.scheduler-block{margin-top:18px}
.capability-grid{display:flex;flex-wrap:wrap;gap:6px}.capability-grid span{padding:5px 8px;border-radius:4px;background:var(--green-soft);color:var(--green);font-size:11px}
.leverage-grid{display:grid;grid-template-columns:repeat(4,minmax(90px,1fr)) minmax(180px,1.6fr);gap:7px;margin:10px 0}
.leverage-grid>div{display:grid;gap:1px;padding:8px 10px;background:var(--paper);border-radius:5px}
.leverage-grid strong{font-size:16px}.leverage-grid .opposite{background:var(--accent-soft)}
.portfolio-table table{min-width:980px}.reason-cell{white-space:normal;min-width:125px;max-width:260px;text-align:left;color:var(--muted)}
.opportunity{grid-template-columns:minmax(0,1.35fr) minmax(320px,31%)}.opportunity table{min-width:650px}
.components{display:grid;grid-template-columns:1fr auto;gap:3px 10px}.components>div{display:contents}.components dd{text-align:right}
.formula-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:6px;margin-top:10px}
.formula-grid>div{padding:8px;background:var(--paper);border-radius:4px}.formula-grid dd{font:11px/1.55 var(--mono);color:var(--muted)}
.role-chain{display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:8px;margin:8px 0 12px}
.role-chain article{position:relative;display:grid;gap:3px;padding:11px;background:var(--paper);border-radius:6px}
.role-chain article>span{position:absolute;right:9px;top:7px;color:var(--line-strong);font:600 20px var(--mono)}
.role-chain small{color:var(--accent);font-weight:600}.role-chain b{font-size:14px}.role-chain code{margin-top:4px;color:var(--muted);font:10px/1.55 var(--mono);white-space:normal}
.role-chain .core{background:var(--accent-soft);box-shadow:inset 0 0 0 1px color-mix(in srgb,var(--accent) 35%,transparent)}
.timeframe-block table+table,.cross-grid+table,.funding-detail+*,.factor-status-grid+*{margin-top:10px}
.verdict-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:8px;margin:10px 0}
.verdict-grid article>div,.funding-detail>div{display:flex;justify-content:space-between;gap:8px;align-items:center}
.verdict-grid dl,.funding-detail dl{display:grid;grid-template-columns:1fr auto;gap:3px 8px;margin-top:7px}.verdict-grid dd,.funding-detail dd{text-align:right}
.gate-tag{display:inline-block;padding:2px 5px;margin-right:3px;border-radius:3px;background:var(--accent-soft);color:var(--accent);font:10px/1.5 var(--mono)}
.gate-tag.off{background:var(--paper);color:var(--faint);text-decoration:line-through}
.cost-assumptions{display:grid;grid-template-columns:repeat(6,minmax(0,1fr));gap:7px}
.cost-assumptions>div,.gate-summary>div,.ops-metrics>div,.scheduler-state>div,.factor-status-grid>div,.support-row>div{display:grid;gap:2px;padding:9px 10px;background:var(--paper);border-radius:5px}
.cost-assumptions strong{font-size:13px}.formula-line{display:block;padding:9px 11px;margin:9px 0;background:var(--console);color:var(--console-muted);border-radius:5px;font:11px/1.65 var(--mono);white-space:normal}
.gate-summary{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:7px}.gate-summary b,.ops-metrics b,.scheduler-state b,.factor-status-grid b,.support-row b{font-size:16px}
.gate-summary .highlight{background:var(--accent-soft);box-shadow:inset 0 0 0 1px color-mix(in srgb,var(--accent) 35%,transparent)}
.gate-scenarios{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:7px;margin-top:7px}
.gate-scenarios article{display:grid;gap:3px;padding:9px 10px;background:var(--paper);border-radius:5px}.gate-scenarios small{color:var(--accent);font-weight:600}.gate-scenarios b{font-size:12px}.gate-scenarios span{font-size:10px;color:var(--muted)}
.scenario-gates{display:grid;grid-template-columns:1fr 1fr;gap:4px 10px}.scenario-gates>div{display:flex;justify-content:space-between;gap:8px;padding:4px 6px;background:var(--surface);border-radius:3px}.scenario-gates dd{text-align:right}
.gate{grid-template-columns:minmax(0,1.45fr) minmax(310px,30%)}.gate table{min-width:720px}
.support-row{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px;margin-top:10px}
.funding .scroll table{min-width:690px}.funding-detail{margin-top:10px;padding-top:10px;border-top:1px solid var(--line)}
.factor-status-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:8px;margin:8px 0 10px}
.factor-status-grid span,.cost-chain article>span{font-size:11px;line-height:1.5;color:var(--muted)}
.factor-status-grid .missing{background:var(--red-soft)}.factor-status-grid .missing b{color:var(--red)}
.audit-strip{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px;margin:0 0 10px}
.audit-strip>div{display:grid;align-content:start;gap:3px;padding:10px 11px;background:var(--paper);border-radius:5px}.audit-strip b{font-size:13px}.audit-strip span{font-size:11px;line-height:1.55;color:var(--muted)}.audit-strip .missing{background:var(--red-soft)}.audit-strip .missing b{color:var(--red)}
.filter-row{gap:6px;margin:8px 0}.filter-row button,.segmented button{padding:6px 9px;border:1px solid var(--line);border-radius:4px;background:var(--surface);color:var(--muted);cursor:pointer}
.filter-row button[aria-pressed=true],.segmented button[aria-pressed=true]{border-color:var(--accent);background:var(--accent);color:white}
.filter-row small{color:inherit}.factors{grid-template-columns:minmax(0,1.45fr) minmax(310px,31%)}.factors table{min-width:780px}
.missing-cell{text-align:left;color:var(--red);white-space:normal}.missing-box{padding:9px;border-left:3px solid var(--red);background:var(--red-soft);color:var(--red)}
.gap-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;margin:8px 0 10px}
.gap-grid article{border-left:3px solid var(--red)}.gap-grid article>div{display:flex;gap:8px;align-items:center}
.gap-grid p{color:var(--ink)}.grade{display:inline-grid;place-items:center;width:23px;height:23px;border-radius:4px;font:700 12px var(--mono)}
.grade.x{background:var(--red);color:white}.grade.d{background:var(--ink);color:white}.grade.c{background:var(--accent-soft);color:var(--accent)}
.cross-grid{display:grid;grid-template-columns:1.25fr .85fr;gap:8px;margin:10px 0}
.cross-grid article{display:grid;align-content:start;gap:5px}
.segmented{display:flex;gap:3px}.segmented button{padding:4px 7px;font-size:11px}
.mini-pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:7px}.mini-pair>div{display:grid;gap:2px;padding:8px;background:var(--surface);border-radius:4px}.mini-pair span{font-size:11px;color:var(--muted)}
.ratio-list{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:6px}.ratio-list>div{display:flex;justify-content:space-between;gap:8px;padding:6px 8px;background:var(--surface);border-radius:4px}.ratio-list span{font-size:11px;color:var(--muted)}
.compact-ledger{margin:3px 0}.ai-layout{display:grid;grid-template-columns:minmax(0,1fr) minmax(260px,25%);gap:16px;align-items:start}
.pipeline{display:grid;grid-template-columns:repeat(6,minmax(0,1fr));gap:7px}
.pipeline article{display:grid;gap:4px;border-top:3px solid var(--accent)}.pipeline article>span{color:var(--accent);font:700 18px var(--mono)}
.pipeline p{margin:0}.pipeline code{font:10px/1.5 var(--mono);color:var(--muted);white-space:normal}.invariant{padding:9px 11px;border-left:3px solid var(--accent);background:var(--accent-soft);color:var(--ink)}
.ai-state .state-pill{display:inline-block;padding:3px 7px;margin:5px 0;border-radius:4px;background:color-mix(in srgb,var(--warning) 9%,var(--surface));color:var(--warning);font-size:11px;font-weight:600}
.deterministic-top{display:grid;grid-template-columns:minmax(250px,.8fr) minmax(0,1.2fr);gap:8px}
.decision-card{padding:13px;border-radius:6px;background:var(--console);color:var(--surface);--muted:var(--console-muted)}
.decision-card strong{display:block;margin:4px 0;font-size:18px}.decision-card span{font-size:12px;color:var(--console-muted)}
.invariant-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:7px}.invariant-grid>div{display:grid;align-content:center;gap:2px;padding:9px;background:var(--paper);border-radius:5px}.invariant-grid b{font-size:12px}
.check-grid{display:grid;grid-template-columns:repeat(7,minmax(0,1fr));gap:6px;margin:10px 0}
.check-grid>div{display:flex;align-items:center;gap:5px;padding:6px;background:var(--paper);border-radius:4px}.check-grid small{font:10px/1.4 var(--mono)}
.local-banner{padding:10px 12px;border-left:3px solid var(--warning);background:color-mix(in srgb,var(--warning) 8%,var(--surface));color:var(--warning);font-weight:500}
.local-banner.compact{margin-top:8px}
.cost-chain{display:grid;grid-template-columns:minmax(0,1fr) auto minmax(0,1fr) auto minmax(0,1fr) auto minmax(0,1fr);gap:7px;align-items:stretch}
.cost-chain article{display:grid;align-content:start;gap:4px}.cost-chain>i{display:grid;place-items:center;font:600 18px var(--mono);color:var(--muted);font-style:normal}
.cost-chain article.result{border-top-color:var(--warning)}.cost-chain article.result span{color:var(--warning)}
.ops-metrics{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:7px;margin:9px 0}
.scheduler-state{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:7px}
.scheduler-contract{margin:8px 0 10px}
.schedule-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:6px;margin:9px 0}
.schedule-grid article{display:grid;gap:3px;padding:9px;background:var(--paper);border-radius:5px}.schedule-grid article.realtime{border-top:3px solid var(--warning)}.schedule-grid small{color:var(--accent);font-weight:600}.schedule-grid span{font-size:10px;color:var(--muted)}.schedule-grid code{font:10px/1.45 var(--mono);color:var(--muted);white-space:normal}
details+details,article{margin-top:0}.operation-block>details{margin-top:0}
.round-three>section:last-child{margin-top:0}.round-three>section:last-child details{padding:0}
summary{font-size:14px;font-weight:600;cursor:pointer}
details h4{margin-top:12px}details ul{padding-left:19px;margin-top:5px}details li{font-size:12px;line-height:1.75;color:var(--muted)}
.gain{color:var(--green)}.loss{color:var(--red)}.ok{color:var(--green);font-weight:600}.bad{color:var(--red);font-weight:600}
@container (max-width:1220px){.console{grid-template-columns:minmax(150px,.65fr) minmax(0,1.35fr)}.console-metrics{grid-column:1/-1}.metric-grid,.verdict-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.pipeline{grid-template-columns:repeat(3,minmax(0,1fr))}.role-chain{grid-template-columns:repeat(5,minmax(180px,1fr));overflow-x:auto;padding-bottom:4px}.cost-assumptions,.ops-metrics{grid-template-columns:repeat(3,minmax(0,1fr))}.schedule-grid{grid-template-columns:repeat(4,minmax(0,1fr))}.check-grid{grid-template-columns:repeat(4,minmax(0,1fr))}}
@container (max-width:900px){.split,.opportunity,.gate,.factors,.ai-layout,.deterministic-top,.boundary-banner{grid-template-columns:minmax(0,1fr)}.note{max-width:none;text-align:left;width:100%}.subhead>.note{width:auto;flex:1;text-align:right}.leverage-grid{grid-template-columns:repeat(4,minmax(0,1fr))}.leverage-grid .opposite{grid-column:1/-1}.formula-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.cross-grid{grid-template-columns:minmax(0,1fr)}.invariant-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.scheduler-state{grid-template-columns:repeat(3,minmax(0,1fr))}.cost-chain{grid-template-columns:minmax(0,1fr)}.cost-chain>i{min-height:14px}.factor-status-grid,.support-row,.audit-strip{grid-template-columns:repeat(2,minmax(0,1fr))}.gate-scenarios{grid-template-columns:repeat(2,minmax(0,1fr))}}
@container (max-width:680px){.stamp{margin-left:0}.console{grid-template-columns:minmax(0,1fr);padding:14px}.console-metrics{grid-template-columns:minmax(0,1fr)}.block{padding:13px}.metric-grid,.verdict-grid,.gap-grid{grid-template-columns:minmax(0,1fr)}.role-chain{grid-template-columns:repeat(5,minmax(165px,1fr))}.pipeline{grid-template-columns:repeat(2,minmax(0,1fr))}.cost-assumptions,.ops-metrics,.gate-summary,.gate-scenarios,.scheduler-state,.factor-status-grid,.audit-strip,.support-row,.schedule-grid,.invariant-grid,.check-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.formula-grid{grid-template-columns:minmax(0,1fr)}.subhead>.note{flex-basis:100%;text-align:left}.scenario-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.leverage-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.leverage-grid .opposite{grid-column:1/-1}.chips{gap:4px}.chips>span{font-size:10px}.console-foot{gap:5px 10px}.section-head{align-items:flex-start}}
@container (max-width:380px){.console-metrics,.pipeline,.schedule-grid,.ops-metrics,.cost-assumptions,.gate-summary,.gate-scenarios,.scheduler-state,.factor-status-grid,.audit-strip,.support-row,.invariant-grid,.check-grid,.scenario-gates{grid-template-columns:minmax(0,1fr)}.ledger{grid-template-columns:minmax(0,1fr)}.ledger dd{text-align:left}.scenario-grid{grid-template-columns:minmax(0,1fr)}}
</style>
