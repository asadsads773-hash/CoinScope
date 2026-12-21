export const FUSION_LEGACY_ALGORITHM_VERSION = 'multi-factor-fusion-v1'
export const FUSION_ALGORITHM_VERSION = 'multi-factor-fusion-v2'
export const FUSION_CURRENT_ALGORITHM_VERSION = FUSION_ALGORITHM_VERSION
export const FUSION_EXPERIMENT_TYPE = 'MULTI_FACTOR_FUSION_V1'
const FUSION_ALGORITHM_VERSIONS = new Set([
  FUSION_LEGACY_ALGORITHM_VERSION, FUSION_CURRENT_ALGORITHM_VERSION,
])
export const DEFAULT_FUSION_REQUEST = Object.freeze({
  bar: '4H',
  bars: 300,
  horizon: 6,
})

const STATUSES = new Set(['QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED'])
const STATUS_LABELS = {
  QUEUED: '排队中',
  RUNNING: '计算中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
}
const GROUP_KINDS = new Set(['SINGLE_FACTOR', 'FUSION', 'LEAVE_ONE_OUT'])
const FACTOR_LABELS = {
  momentum: '价格动量',
  deviation: '价格偏离',
  volatility: '实现波动率',
  constant: '常数因子',
  momentum_copy: '重复动量',
}

export class FusionSchemaError extends Error {
  constructor(message) {
    super(message)
    this.name = 'FusionSchemaError'
  }
}

function object(value, label) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    throw new FusionSchemaError(`${label}格式无效。`)
  }
  return value
}

function text(value, label, optional = false) {
  if (optional && (value === null || value === undefined)) return null
  if (typeof value !== 'string' || value.length > 2048) throw new FusionSchemaError(`${label}格式无效。`)
  return value
}

function finite(value, label, optional = false) {
  if (optional && (value === null || value === undefined)) return null
  if (typeof value !== 'number' || !Number.isFinite(value)) throw new FusionSchemaError(`${label}格式无效。`)
  return value
}

function integer(value, label) {
  if (!Number.isSafeInteger(value)) throw new FusionSchemaError(`${label}格式无效。`)
  return value
}

function bool(value, label) {
  if (typeof value !== 'boolean') throw new FusionSchemaError(`${label}格式无效。`)
  return value
}

function array(value, label) {
  if (!Array.isArray(value)) throw new FusionSchemaError(`${label}格式无效。`)
  return value
}

function optionalArray(value, label) {
  if (value === null || value === undefined) return []
  return array(value, label)
}

function sha256(value, label) {
  const digest = text(value, label)
  if (!/^[0-9a-f]{64}$/i.test(digest)) throw new FusionSchemaError(`${label}格式无效。`)
  return digest.toLowerCase()
}

function timestamp(value, label, optional = false) {
  if (optional && (value === null || value === undefined)) return null
  const stamp = text(value, label)
  if (!Number.isFinite(Date.parse(stamp))) throw new FusionSchemaError(`${label}格式无效。`)
  return stamp
}

function instrument(value, label) {
  const id = text(value, label)
  if (!/^[A-Z0-9]{1,20}-USDT-SWAP$/.test(id)) throw new FusionSchemaError(`${label}格式无效。`)
  return id
}

export function taskIdParam(value) {
  return typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)
    ? value : ''
}

export function withTaskQuery(query, taskId) {
  const next = { ...query }
  const id = taskIdParam(taskId)
  if (id) next.fusionTask = id
  else delete next.fusionTask
  return next
}

export function newIdempotencyKey(cryptoSource = globalThis.crypto) {
  if (cryptoSource && typeof cryptoSource.randomUUID === 'function') return cryptoSource.randomUUID()
  const bytes = new Uint8Array(16)
  if (cryptoSource && typeof cryptoSource.getRandomValues === 'function') cryptoSource.getRandomValues(bytes)
  else for (let index = 0; index < bytes.length; index++) bytes[index] = Math.floor(Math.random() * 256)
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = [...bytes].map(value => value.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

export function fusionStatusLabel(status) {
  return STATUS_LABELS[status] ?? '未知状态'
}

export function factorLabel(id) {
  return FACTOR_LABELS[id] ?? id
}

export function groupLabel(group) {
  if (group.kind === 'FUSION') return '多因子融合'
  if (group.kind === 'SINGLE_FACTOR') return `单因子 · ${factorLabel(group.factorIds[0])}`
  return `移除 · ${factorLabel(group.removedFactorId ?? '')}`
}

export function formatReturn(value) {
  return Number.isFinite(value) ? `${(value * 100).toFixed(4)}%` : '—'
}

export function formatExposure(value) {
  return Number.isFinite(value) ? value.toFixed(4) : '—'
}

export function formatFactorNumber(value) {
  return Number.isFinite(value) ? value.toFixed(4) : '—'
}

export function normalizeFusionSettings(value) {
  const data = object(value, '融合设置')
  return {
    configuredEnabled: bool(data.configuredEnabled, '部署开关'),
    operatorEnabled: bool(data.operatorEnabled, '任务开关'),
    enabled: bool(data.enabled, '融合开关'),
    updatedBy: text(data.updatedBy, '更新人', true),
    updatedAt: timestamp(data.updatedAt, '更新时间', true),
  }
}

export function normalizeFusionRequest(value) {
  const data = object(value, '融合请求')
  if (!Array.isArray(data.instIds) || data.instIds.length < 2 || data.instIds.length > 4) {
    throw new FusionSchemaError('融合请求需要 2 至 4 个合约。')
  }
  const instIds = data.instIds.map((item, index) => instrument(item, `合约 ${index + 1}`))
  if (new Set(instIds).size !== instIds.length) throw new FusionSchemaError('融合请求包含重复合约。')
  const bar = text(data.bar, '周期')
  if (!['15m', '1H', '4H'].includes(bar)) throw new FusionSchemaError('融合周期无效。')
  const bars = integer(data.bars, 'K 线根数')
  const horizon = integer(data.horizon, '观察期')
  if (bars < 300 || bars > 600 || ![1, 3, 6].includes(horizon)) {
    throw new FusionSchemaError('融合窗口或观察期无效。')
  }
  return { instIds, bar, bars, horizon }
}

function normalizePeriod(value, index) {
  const period = object(value, `第 ${index + 1} 个交易期`)
  if (period.weights === null || typeof period.weights !== 'object' || Array.isArray(period.weights)) {
    throw new FusionSchemaError('交易期权重无效。')
  }
  const weights = Object.fromEntries(Object.entries(period.weights).map(([key, entry]) => [
    instrument(key, '交易期权重合约'), finite(entry, '交易期权重'),
  ]))
  const returns = Object.fromEntries(Object.entries(object(period.returns, '交易期收益')).map(([key, entry]) => [
    instrument(key, '交易期收益合约'), finite(entry, '交易期收益'),
  ]))
  return {
    sampleIndex: integer(period.sampleIndex, '样本序号'),
    signalAt: integer(period.signalAt, '信号时点'),
    entryAt: integer(period.entryAt, '入场时点'),
    exitAt: integer(period.exitAt, '退出时点'),
    weights,
    returns,
    directions: object(period.directions, '交易方向'),
    scores: object(period.scores, '融合得分'),
    longExposure: finite(period.longExposure, '多头敞口'),
    shortExposure: finite(period.shortExposure, '空头敞口'),
    grossExposure: finite(period.grossExposure, '总敞口'),
    signedExposure: finite(period.signedExposure, '净敞口'),
    marketReturn: finite(period.marketReturn, '市场基准收益'),
    grossPnl: finite(period.grossPnl, '毛收益'),
    cost: finite(period.cost, '成本'),
    net: finite(period.net, '净收益'),
    benchmarkGrossPnl: finite(period.benchmarkGrossPnl, '基准毛收益'),
    benchmarkCost: finite(period.benchmarkCost, '基准成本'),
    benchmarkNet: finite(period.benchmarkNet, '基准净收益'),
    deltaVsBaseline: finite(period.deltaVsBaseline, '基准增量'),
    benchmarkExposure: (() => {
      const exposure = object(period.benchmarkExposure, '基准敞口')
      return {
        longExposure: finite(exposure.longExposure, '基准多头敞口'),
        shortExposure: finite(exposure.shortExposure, '基准空头敞口'),
        grossExposure: finite(exposure.grossExposure, '基准总敞口'),
        signedExposure: finite(exposure.signedExposure, '基准净敞口'),
      }
    })(),
    missingFactors: array(period.missingFactors, '缺失因子').map(item => text(item, '缺失因子')),
  }
}

function normalizeSummary(value, label) {
  const summary = object(value, label)
  return {
    net: finite(summary.net, `${label}净收益`),
    grossPnl: finite(summary.grossPnl, `${label}毛收益`),
    cost: finite(summary.cost, `${label}成本`),
    benchmarkNet: finite(summary.benchmarkNet, `${label}基准净收益`),
    deltaVsBaseline: finite(summary.deltaVsBaseline, `${label}基准增量`),
    periods: integer(summary.periods, `${label}交易期数`),
    tradeLegs: integer(summary.tradeLegs, `${label}交易腿数`),
    positivePeriods: integer(summary.positivePeriods, `${label}正收益期数`),
    maxDrawdown: finite(summary.maxDrawdown, `${label}最大回撤`),
    skippedPeriods: integer(summary.skippedPeriods, `${label}跳过期数`),
  }
}

function normalizeGroup(value, index) {
  const group = object(value, `分组 ${index + 1}`)
  const kind = text(group.kind, '分组类型')
  if (!GROUP_KINDS.has(kind)) throw new FusionSchemaError('融合分组类型无效。')
  const factorIds = array(group.factorIds, '分组成员').map(item => text(item, '因子编号'))
  const periods = array(group.periods, '分组交易期').map(normalizePeriod)
  const skipped = array(group.skipped, '跳过期').map(item => object(item, '跳过期'))
  const comparability = object(group.comparability, '可比条件')
  return {
    id: text(group.id, '分组编号'),
    kind,
    factorIds,
    removedFactorId: text(group.removedFactorId, '移除因子', true),
    weights: object(group.weights, '训练权重'),
    orientation: object(group.orientation, '训练方向'),
    weightMethod: text(group.weightMethod, '权重方法'),
    clusters: array(group.clusters, '分组聚类'),
    summary: normalizeSummary(group.summary, '分组'),
    benchmarkMethod: text(group.benchmarkMethod, '基准方法'),
    periods,
    skipped,
    comparability,
  }
}

function normalizeFactors(value) {
  return array(value, '因子结果').map((item, index) => {
    const factor = object(item, `因子 ${index + 1}`)
    return {
      id: text(factor.id, '因子编号'),
      version: integer(factor.version, '因子版本'),
      formula: text(factor.formula, '因子公式'),
      lookback: integer(factor.lookback, '回看期'),
      trainIc: finite(factor.trainIc, '训练 IC', true),
      trainIcSamples: integer(factor.trainIcSamples, '训练 IC 样本'),
      orientation: integer(factor.orientation, '训练方向'),
      weight: finite(factor.weight, '融合权重'),
      clusterId: text(factor.clusterId, '相关簇'),
      missingTraining: integer(factor.missingTraining, '训练缺失'),
      missingEvaluation: integer(factor.missingEvaluation, '验证缺失'),
      leaveOneOutDelta: finite(factor.leaveOneOutDelta, '移除增量'),
      groupStrategyDelta: finite(factor.groupStrategyDelta, '整组策略差额', true),
      coverageAndSkipDelta: finite(factor.coverageAndSkipDelta, '跳过与覆盖差额', true),
      matchedSamples: factor.matchedSamples === undefined ? null : integer(factor.matchedSamples, '同 subsets 样本数'),
      recomputedSamples: factor.recomputedSamples === undefined ? null : integer(factor.recomputedSamples, '复算样本数'),
      comparable: factor.comparable === undefined ? null : bool(factor.comparable, '同 subsets 可比性'),
      leaveOneOutMethod: text(factor.leaveOneOutMethod, '移除贡献方法', true),
      negativeIncrement: bool(factor.negativeIncrement, '负增量'),
      noIncrement: bool(factor.noIncrement, '零增量'),
      leaveOneOutGroup: text(factor.leaveOneOutGroup, '移除分组'),
    }
  })
}

function normalizeCorrelations(value, factors) {
  const data = object(value, '相关性')
  const ids = array(data.factorIds, '相关性因子').map(item => text(item, '相关性因子'))
  const matrix = array(data.matrix, '相关矩阵').map(row => {
    const values = array(row, '相关矩阵行')
    if (values.length !== ids.length) throw new FusionSchemaError('相关矩阵维度无效。')
    return values.map(item => finite(item, '相关系数', true))
  })
  const expected = factors.map(item => item.id).sort()
  if (matrix.length !== ids.length || [...ids].sort().join('|') !== expected.join('|')) {
    throw new FusionSchemaError('相关矩阵与因子列表不一致。')
  }
  return {
    factorIds: ids,
    matrix,
    observations: array(data.observations, '相关样本数'),
    threshold: finite(data.threshold, '相关阈值'),
  }
}

export function normalizeFusionReport(value) {
  const report = object(value, '融合结果')
  const algorithmVersion = text(report.algorithmVersion, '算法版本')
  if (text(report.experimentType, '实验类型') !== FUSION_EXPERIMENT_TYPE
      || !FUSION_ALGORITHM_VERSIONS.has(algorithmVersion)) {
    throw new FusionSchemaError('融合结果版本不受支持。')
  }
  const factors = normalizeFactors(report.factors)
  const current = algorithmVersion === FUSION_CURRENT_ALGORITHM_VERSION
  if (current) {
    const costModel = object(report.costModel, '费用模型')
    if (text(costModel.version, '费用模型版本') !== FUSION_CURRENT_ALGORITHM_VERSION
        || text(costModel.source, '费用来源') !== 'FIXED_RESEARCH_ASSUMPTION'
        || text(costModel.basis, '费用口径') !== 'OPEN_AND_CLOSE_NOTIONAL'
        || text(costModel.scope, '成本适用范围') !== 'ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS'
        || finite(costModel.openBps, '开仓基点') !== 10
        || finite(costModel.closeBps, '平仓基点') !== 10
        || typeof costModel.fundingIncluded !== 'boolean') {
      throw new FusionSchemaError('融合费用口径证据不完整。')
    }
    for (const factor of factors) {
      finite(factor.groupStrategyDelta, '整组策略差额')
      finite(factor.coverageAndSkipDelta, '跳过与覆盖差额')
      integer(factor.matchedSamples, '同 subsets 样本数')
      integer(factor.recomputedSamples, '复算样本数')
      bool(factor.comparable, '同 subsets 可比性')
      text(factor.leaveOneOutMethod, '移除贡献方法')
    }
    for (const [factorId, item] of Object.entries(object(report.contribution, '逐一移除贡献'))) {
      finite(item.delta, `${factorId} 整组差额`)
      finite(item.subsetContribution, `${factorId} 子集贡献`)
      finite(item.coverageAndSkipDelta, `${factorId} 跳过与覆盖差额`)
      integer(item.matchedSamples, `${factorId} 同 subsets 样本数`)
      integer(item.recomputedSamples, `${factorId} 复算样本数`)
      bool(item.comparable, `${factorId} 同 subsets 可比性`)
      text(item.method, `${factorId} 贡献方法`)
    }
  }
  const groups = array(report.groups, '融合分组').map(normalizeGroup)
  const groupIds = new Set(groups.map(item => item.id))
  const expectedGroups = ['fusion', ...factors.flatMap(item => [`single:${item.id}`, `without:${item.id}`])]
  if (expectedGroups.some(id => !groupIds.has(id))) throw new FusionSchemaError('融合分组不完整。')
  const factorScan = object(report.factorScan, '因子登记来源')
  const registry = object(report.registry, '因子注册表')
  const conditions = object(report.conditions, '固定条件')
  for (const field of ['costBpsPerSide', 'grossExposure', 'longExposure', 'shortExposure',
    'maxInstrumentWeight', 'trainingRatioPpm', 'correlationThreshold']) {
    finite(conditions[field], `固定条件 ${field}`)
  }
  if (current && (conditions.costBasis !== 'OPEN_AND_CLOSE_NOTIONAL'
      || conditions.costSource !== 'FIXED_RESEARCH_ASSUMPTION'
      || conditions.costScope !== 'ALL_STRATEGY_BENCHMARK_SINGLE_FACTOR_AND_LEAVE_ONE_OUT_GROUPS'
      || conditions.openCostBps !== 10 || conditions.closeCostBps !== 10
      || typeof conditions.fundingIncluded !== 'boolean'
      || conditions.fundingIncluded !== report.costModel.fundingIncluded)) {
    throw new FusionSchemaError('固定成本条件与费用模型不一致。')
  }
  return {
    experimentType: FUSION_EXPERIMENT_TYPE,
    algorithmVersion,
    inputSha256: sha256(report.inputSha256, '输入摘要'),
    normalizedInputSha256: sha256(report.normalizedInputSha256, '规范化输入摘要'),
    experimentSha256: sha256(report.experimentSha256, '实验摘要'),
    registryDigest: sha256(report.registryDigest, '注册表摘要'),
    factorScan: object(factorScan, '因子登记来源'),
    registry: object(registry, '因子注册表'),
    conditions,
    costModel: current ? (() => {
      const costModel = object(report.costModel, '费用模型')
      return {
        version: text(costModel.version, '费用模型版本'),
        source: text(costModel.source, '费用来源'),
        basis: text(costModel.basis, '费用口径'),
        openBps: finite(costModel.openBps, '开仓基点'),
        closeBps: finite(costModel.closeBps, '平仓基点'),
        fundingIncluded: bool(costModel.fundingIncluded, '是否含资金费'),
        scope: text(costModel.scope, '成本适用范围'),
      }
    })() : null,
    legacyLimitations: current ? [] : optionalArray(report.legacyLimitations, '旧公式限制'),
    training: object(report.training, '训练期'),
    evaluation: object(report.evaluation, '验证期'),
    factors,
    correlations: normalizeCorrelations(report.correlations, factors),
    clusters: array(report.clusters, '因子相关簇'),
    contribution: object(report.contribution, '逐一移除贡献'),
    groups,
  }
}

function normalizeRequest(value) {
  if (value === null || value === undefined) return null
  try {
    return normalizeFusionRequest(value)
  } catch {
    return null
  }
}

export function normalizeFusionTask(value) {
  const task = object(value, '融合任务')
  const status = text(task.status, '任务状态')
  if (!STATUSES.has(status)) throw new FusionSchemaError('融合任务状态无效。')
  return {
    taskId: text(task.taskId, '任务号'),
    taskType: text(task.taskType, '任务类型'),
    status,
    progress: finite(task.progress, '任务进度'),
    message: text(task.message, '任务消息'),
    requestDigest: sha256(task.requestDigest, '请求摘要'),
    inputDigest: sha256(task.inputDigest, '输入摘要'),
    strategyVersion: text(task.strategyVersion, '策略版本'),
    algorithmVersion: text(task.algorithmVersion, '算法版本'),
    createdAt: timestamp(task.createdAt, '创建时间'),
    startedAt: timestamp(task.startedAt, '开始时间', true),
    finishedAt: timestamp(task.finishedAt, '完成时间', true),
    updatedAt: timestamp(task.updatedAt, '更新时间'),
    failureCode: text(task.failureCode, '失败代码', true),
    failureReason: text(task.failureReason, '失败原因', true),
    request: normalizeRequest(task.request),
  }
}

function normalizeEvent(value) {
  const event = object(value, '任务事件')
  return {
    sequence: integer(event.sequence, '事件序号'),
    kind: text(event.kind, '事件类型'),
    at: timestamp(event.at, '事件时间'),
    payload: object(event.payload, '事件内容'),
  }
}

export function normalizeFusionDetail(value) {
  const task = normalizeFusionTask(value)
  const data = object(value, '融合详情')
  let result = null
  if (data.result !== null && data.result !== undefined) result = normalizeFusionReport(data.result)
  if (result && result.algorithmVersion !== task.algorithmVersion) {
    throw new FusionSchemaError('任务与结果的算法版本不一致。')
  }
  if (task.status === 'SUCCEEDED' && !result) throw new FusionSchemaError('已完成任务缺少融合结果。')
  const events = array(data.events, '任务事件').map(normalizeEvent)
    .sort((left, right) => left.sequence - right.sequence)
  return { ...task, result, events }
}

export function normalizeFusionList(value) {
  const data = object(value, '融合任务列表')
  const tasks = array(data.tasks, '任务列表').map(normalizeFusionTask)
  return { tasks, settings: normalizeFusionSettings(data.settings) }
}
