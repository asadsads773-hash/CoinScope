export const outOfSampleStatusLabels = {
  REGISTERED: '计划已锁定',
  RUNNING: '滚动验证中',
  WAITING_FOR_NEW_SAMPLE: '待取得新样本',
  WAITING_FOR_DATA: '保留期数据未备齐',
  READY_FOR_HOLDOUT: '保留期已封存',
  COMPLETED: '保留期已得出结论',
  FAILED: '验证失败',
  NEEDS_PLAN_REBUILD: '需要重建方案',
  INTERRUPTED: '查看进程中断',
  DISABLED: '已停用',
}

export const outOfSampleEventLabels = {
  PLAN_LOCKED: '锁定计划、区间、间隔和成本',
  DEVELOPMENT_STARTED: '开始训练与滚动验证',
  DEVELOPMENT_WAITING_FOR_NEW_SAMPLE: '开发窗不足，等待新样本',
  DEVELOPMENT_COMPLETED: '滚动验证完成',
  DEVELOPMENT_FAILED: '开发窗失败',
  VERSION_FROZEN: '冻结版本、参数和标准化',
  HOLDOUT_WAITING_FOR_DATA: '保留期数据未备齐，未打开样本',
  HOLDOUT_VIEW_STARTED: '原子预占最终保留期',
  HOLDOUT_SAMPLE_OPENED: '最终保留期样本已打开',
  HOLDOUT_VIEW_COMPLETED: '最终保留期已计算并得出结论',
  HOLDOUT_VIEW_FAILED: '已打开样本但查看失败，窗口已消耗',
  HOLDOUT_VIEW_INTERRUPTED: '查看进程中断，窗口按已消耗处理',
  EXECUTION_LOCK_CHANGED: '规格或代码版本变化，需要重建方案',
  HOLDOUT_REFUSED_ALREADY_VIEWED: '拒绝重复窗口冒充新样本',
  REPEATED_CACHED_VIEW: '重复查看首次缓存',
  DISABLED: '停用本项任务',
}

export const outOfSampleHoldoutLabels = {
  UNSEEN: '尚未查看',
  WAITING_FOR_DATA: '数据未备齐，可同版重试',
  CLAIMED: '已原子预占，等待打开',
  OPENED: '样本已打开',
  COMPLETED: '已得出结论，窗口已消耗',
  FAILED_CONSUMED: '打开后失败，窗口已消耗',
  INTERRUPTED: '进程中断，窗口不可重试',
  OVERLAP_BLOCKED: '相交窗口已被占用，拒绝独立标记',
}

export const outOfSampleObservationLabels = {
  HISTORICAL_BLIND: '历史盲测',
  PREREGISTERED_FORWARD: '预注册前向观察',
}

export const OUT_OF_SAMPLE_DATASET = 'coinscope-market-candles'
export const OUT_OF_SAMPLE_ALGORITHM = 'oos-walk-forward-2'
export const OUT_OF_SAMPLE_EVIDENCE = 'oos-evidence-v2'

const bars = new Set(['15m', '1H', '4H'])
const millisByBar = { '15m': 900000, '1H': 3600000, '4H': 14400000 }
const observations = new Set(Object.keys(outOfSampleObservationLabels))
const statuses = new Set(Object.keys(outOfSampleStatusLabels))
const holdoutStatuses = new Set(Object.keys(outOfSampleHoldoutLabels))
const versionStatuses = new Set(['RUNNING', 'WAITING_FOR_NEW_SAMPLE', 'READY_FOR_HOLDOUT',
  'FAILED', 'NEEDS_PLAN_REBUILD', 'INTERRUPTED'])
const dispositions = new Set(['FIRST_INDEPENDENT_VIEW', 'REPEATED_CACHED_VIEW',
  'WAITING_FOR_NEW_SAMPLE', 'WAITING_FOR_DATA', 'FAILED_CONSUMED', 'INTERRUPTED',
  'NEEDS_PLAN_REBUILD', 'NEEDS_PLAN_REBUILD_CONSUMED', 'FAILED'])

export function newIdempotencyKey() {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  return `oos-${Date.now()}-${Math.random().toString(36).slice(2)}`
}

function integer(value, minimum, maximum) {
  const number = Number(value)
  return Number.isSafeInteger(number) && number >= minimum && number <= maximum ? number : null
}

function finite(value, minimum, maximum) {
  const number = Number(value)
  return Number.isFinite(number) && number >= minimum && number <= maximum ? number : null
}

export function outOfSampleValidation(form, candidateText) {
  if (!/^[A-Z0-9]+-USDT-SWAP$/.test(form.instId || '')) return '请选择有效的 USDT 永续合约。'
  if (!bars.has(form.bar)) return '周期仅支持 15m、1H、4H。'
  if (!/^[a-z0-9][a-z0-9-]{1,63}$/.test(form.templateId || '')) return '请选择策略模板。'
  if (form.dataset !== undefined && form.dataset !== OUT_OF_SAMPLE_DATASET) {
    return '数据集必须为已登记的 CoinScope 行情数据集。'
  }
  if (!observations.has(form.observationType || 'HISTORICAL_BLIND')) {
    return '请选择历史盲测或预注册前向观察。'
  }
  const warmup = integer(form.warmupBars, 0, 2000)
  const initial = integer(form.initialTrainBars, 1, 3000)
  const validation = integer(form.validationBars, 1, 3000)
  const folds = integer(form.validationFolds, 2, 12)
  const embargo = integer(form.embargoBars, 1, 1000)
  const horizon = integer(form.labelHorizonBars, 1, 20)
  const holdout = integer(form.holdoutBars, 1, 3000)
  if ([warmup, initial, validation, folds, embargo, horizon, holdout].some(value => value === null)) {
    return '训练、滚动验证、折数、间隔和最终保留期必须填写规定范围内的整数。'
  }
  const minimumWindow = 300 + horizon
  if (Math.min(initial, validation, holdout) < minimumWindow) {
    return `训练、每个滚动验证窗口和最终保留期都必须提供至少 300 个标签完整样本（含 ${horizon} 根边界）。`
  }
  if (embargo < horizon) return '间隔根数不得小于标签跨度，禁止标签跨界。'
  const hasAnchor = form.anchorEndMs !== undefined && form.anchorEndMs !== null
    && String(form.anchorEndMs).trim() !== ''
  const anchor = hasAnchor ? integer(form.anchorEndMs, 1, 10000000000000000) : null
  if (hasAnchor && (anchor === null || anchor % millisByBar[form.bar] !== 0)) {
    return '保留期截止时间必须为与周期对齐的毫秒时间戳。'
  }
  if ((form.observationType || 'HISTORICAL_BLIND') === 'PREREGISTERED_FORWARD' && !hasAnchor) {
    return '预注册前向观察必须填写尚未结束的截止时间。'
  }
  const dev = initial + folds * (embargo + validation) + embargo
  if (warmup + dev + holdout > 3000) return '完整时间边界超过 3,000 根 K 线，请缩短窗口。'
  if (finite(form.capital, 200, 100000000) === null) return '验证资金需为 200 至 100,000,000 USDT。'
  if (finite(form.ratePercent, 0.0001, 1) === null) return '单边手续费率需为 0.0001% 至 1%。'
  if (finite(form.slippageBps, 0.01, 100) === null) return '单边滑点需为 0.01 至 100 bps。'
  if (finite(form.unitVolume, 0.00000001, 100) === null) return '每策略单位张数需大于 0 且不超过 100。'
  const candidates = parseCandidates(candidateText)
  if (candidates.error) return candidates.error
  return ''
}

export function parseCandidates(value) {
  let parsed
  try {
    parsed = typeof value === 'string' ? JSON.parse(value) : value
  } catch {
    return { error: '参数候选必须是有效 JSON 数组。' }
  }
  if (!Array.isArray(parsed) || parsed.length < 1 || parsed.length > 12) {
    return { error: '参数候选数量必须为 1 至 12 个。' }
  }
  const candidates = []
  for (const item of parsed) {
    if (!item || typeof item !== 'object' || Array.isArray(item)
        || Object.keys(item).length !== 1 || !item.parameters
        || typeof item.parameters !== 'object' || Array.isArray(item.parameters)
        || Object.keys(item.parameters).length < 1 || Object.keys(item.parameters).length > 16) {
      return { error: '每个参数候选必须只包含 parameters 对象。' }
    }
    const parameters = {}
    for (const [key, raw] of Object.entries(item.parameters)) {
      if (!/^[a-z][a-z0-9_]{0,63}$/.test(key) || typeof raw === 'boolean'
          || !Number.isFinite(Number(raw))) {
        return { error: `参数候选 ${key} 必须是有限数值。` }
      }
      parameters[key] = Number(raw)
    }
    candidates.push({ parameters })
  }
  return { candidates }
}

export function outOfSampleCreatePayload(form) {
  const payload = {
    idempotencyKey: form.idempotencyKey,
    dataset: OUT_OF_SAMPLE_DATASET,
    observationType: form.observationType || 'HISTORICAL_BLIND',
    templateId: form.templateId,
    instId: form.instId,
    bar: form.bar,
    warmupBars: Number(form.warmupBars),
    initialTrainBars: Number(form.initialTrainBars),
    validationBars: Number(form.validationBars),
    validationFolds: Number(form.validationFolds),
    embargoBars: Number(form.embargoBars),
    labelHorizonBars: Number(form.labelHorizonBars),
    holdoutBars: Number(form.holdoutBars),
    costs: {
      capital: Number(form.capital),
      rate: Number(form.ratePercent) / 100,
      slippageBps: Number(form.slippageBps),
      unitVolume: Number(form.unitVolume),
    },
  }
  if (form.anchorEndMs !== undefined && form.anchorEndMs !== null
      && String(form.anchorEndMs).trim() !== '') {
    payload.anchorEndMs = Number(form.anchorEndMs)
  }
  return payload
}

const isText = value => typeof value === 'string' && value.trim().length > 0
const isCount = value => Number.isSafeInteger(value) && value >= 0
const isTime = value => Number.isSafeInteger(value) && value > 0
const isDigest = value => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value)
const optionalDigest = value => value === null || value === undefined || isDigest(value)
const finiteNumber = value => typeof value === 'number' && Number.isFinite(value)
const isDate = value => typeof value === 'string' && Number.isFinite(Date.parse(value))
const isDecimalText = value => typeof value === 'string' && value.length > 0
  && Number.isFinite(Number(value)) && Number(value) > 0
const sameKeys = (value, keys) => value && typeof value === 'object' && !Array.isArray(value)
  && Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key))

function validExecutionLock(plan) {
  const lock = plan.executionLock
  const contract = lock?.contract
  const execution = lock?.execution
  const engine = lock?.engine
  return sameKeys(lock, ['algorithmVersion', 'templateId', 'strategyVersion',
      'strategyCodeDigest', 'engine', 'matchingRule', 'contract', 'execution'])
    && lock.algorithmVersion === OUT_OF_SAMPLE_ALGORITHM
    && lock.templateId === plan.templateId
    && isText(lock.strategyVersion) && isDigest(lock.strategyCodeDigest)
    && isText(lock.matchingRule)
    && sameKeys(engine, ['name', 'version', 'ctaVersion', 'ctaCommit'])
    && isText(engine.name) && isText(engine.version)
    && isText(engine.ctaVersion) && isText(engine.ctaCommit)
    && sameKeys(contract, ['instId', 'ctType', 'settleCcy', 'ctValCcy', 'state',
      'ctVal', 'lotSz', 'minSz', 'tickSz']) && contract.instId === plan.instId
    && isText(contract.ctType) && isText(contract.settleCcy) && isText(contract.ctValCcy)
    && isText(contract.state)
    && ['ctVal', 'lotSz', 'minSz', 'tickSz'].every(key => isDecimalText(contract[key]))
    && sameKeys(execution, ['capital', 'rate', 'slippageBps', 'unitVolume', 'priceTick',
      'includeFunding', 'seed'])
    && ['capital', 'rate', 'slippageBps', 'unitVolume', 'priceTick']
      .every(key => isDecimalText(execution[key]))
    && typeof execution.includeFunding === 'boolean' && isCount(execution.seed)
    && execution.capital === plan.costs.capital && execution.rate === plan.costs.rate
    && execution.slippageBps === plan.costs.slippageBps
    && execution.unitVolume === plan.costs.unitVolume
    && execution.priceTick === contract.tickSz
}

function validPeriod(period) {
  return period && finiteNumber(period.netReturnPercent) && finiteNumber(period.stressReturnPercent)
    && isCount(period.closedTradeCount) && period.labelBoundary
    && isDate(period.labelBoundary.decisionAt) && isDate(period.labelBoundary.labelEndAt)
    && isDate(period.labelBoundary.windowEnd)
    && Date.parse(period.labelBoundary.labelEndAt) <= Date.parse(period.labelBoundary.windowEnd)
}

function validPlan(plan) {
  if (!plan || !bars.has(plan.bar)) return false
  const interval = millisByBar[plan.bar]
  const minimumWindow = 300 + plan.labelHorizonBars
  const devBars = plan.initialTrainBars
    + plan.validationFolds * (plan.embargoBars + plan.validationBars) + plan.embargoBars
  return plan && plan.schemaVersion === 2 && plan.algorithmVersion === OUT_OF_SAMPLE_ALGORITHM
    && plan.dataset === OUT_OF_SAMPLE_DATASET && observations.has(plan.observationType)
    && isText(plan.templateId) && /^[A-Z0-9]+-USDT-SWAP$/.test(plan.instId)
    && bars.has(plan.bar) && isDigest(plan.planDigest) && isDigest(plan.holdoutKey)
    && isDigest(plan.executionLockDigest)
    && ['warmupBars', 'initialTrainBars', 'validationBars', 'validationFolds',
      'embargoBars', 'labelHorizonBars', 'holdoutBars'].every(key => isCount(plan[key]))
    && ['inputStartMs', 'trainStartMs', 'developmentEndMs', 'holdoutStartMs', 'holdoutEndMs']
      .every(key => isTime(plan[key]))
    && plan.inputStartMs < plan.trainStartMs && plan.trainStartMs < plan.developmentEndMs
    && plan.developmentEndMs < plan.holdoutStartMs && plan.holdoutStartMs < plan.holdoutEndMs
    && plan.validationFolds >= 2 && plan.embargoBars >= plan.labelHorizonBars
    && Math.min(plan.initialTrainBars, plan.validationBars, plan.holdoutBars) >= minimumWindow
    && plan.inputStartMs + plan.warmupBars * interval === plan.trainStartMs
    && plan.trainStartMs + devBars * interval === plan.holdoutStartMs
    && plan.developmentEndMs + plan.embargoBars * interval === plan.holdoutStartMs
    && plan.holdoutStartMs + plan.holdoutBars * interval === plan.holdoutEndMs
    && plan.warmupBars + devBars + plan.holdoutBars <= 3000
    && plan.costs && ['capital', 'rate', 'slippageBps', 'unitVolume'].every(key =>
      typeof plan.costs[key] === 'string' && Number.isFinite(Number(plan.costs[key])) && Number(plan.costs[key]) > 0)
    && validExecutionLock(plan)
}

export function validOutOfSampleSnapshot(value) {
  if (!value || typeof value !== 'object' || !isText(value.taskId) || !statuses.has(value.status)
      || typeof value.taskEnabled !== 'boolean' || !isText(value.createdBy)
      || !isTime(value.createdAtMs) || !isTime(value.updatedAtMs)
      || !isDigest(value.planDigest) || !isDigest(value.holdoutKey) || !validPlan(value.plan)
      || value.plan.planDigest !== value.planDigest || value.plan.holdoutKey !== value.holdoutKey
      || !Array.isArray(value.versions) || !Array.isArray(value.viewLog)
      || !value.holdout || !holdoutStatuses.has(value.holdout.status)) return false
  if (value.viewDisposition !== undefined && value.viewDisposition !== null
      && !dispositions.has(value.viewDisposition)) return false
  const versions = value.versions
  if (!versions.every((item, index) => item && item.number === index + 1
      && versionStatuses.has(item.status)
      && isDigest(item.candidateDigest) && optionalDigest(item.parameterDigest)
      && optionalDigest(item.inputDigest) && optionalDigest(item.resultDigest)
      && isTime(item.createdAtMs) && isTime(item.updatedAtMs))) return false
  for (const item of versions) {
    if (item.result !== undefined && item.result !== null) {
      if (item.status !== 'READY_FOR_HOLDOUT' || item.result.mode !== 'development'
          || item.result.status !== 'READY_FOR_HOLDOUT'
          || item.result.algorithmVersion !== OUT_OF_SAMPLE_ALGORITHM
          || item.result.evidenceVersion !== OUT_OF_SAMPLE_EVIDENCE
          || item.result.executionLockDigest !== value.plan.executionLockDigest
          || item.result.planDigest !== value.planDigest || item.result.holdoutKey !== value.holdoutKey
          || item.result.parameterDigest !== item.parameterDigest || item.result.inputDigest !== item.inputDigest
          || !isText(item.version) || !Array.isArray(item.result.folds) || !item.result.folds.length
          || !item.result.standardization || !isDigest(item.result.standardization.fitDigest)
          || !item.result.folds.every((fold, foldIndex) => fold && fold.number === foldIndex + 1
            && validPeriod(fold.training) && validPeriod(fold.validation)
            && fold.selectedParameters && typeof fold.selectedParameters === 'object'
            && isDigest(fold.parameterDigest))
          || !finiteNumber(item.result.standardization.meanDailyReturn)
          || !finiteNumber(item.result.standardization.scaleDailyReturn)
          || !isCount(item.result.standardization.sampleCount)
          || !isTime(item.result.standardization.maxObservedAt)
          || item.result.holdout?.state !== 'SEALED'
          || item.result.holdout.result !== undefined && item.result.holdout.result !== null
          || item.result.holdout.inputDigest !== undefined && item.result.holdout.inputDigest !== null) return false
    }
  }
  let previousId = 0
  if (!value.viewLog.every(event => {
    if (!event || !Number.isSafeInteger(event.id) || event.id <= previousId
        || !isText(event.eventType) || !isText(event.actor) || !isTime(event.occurredAtMs)) return false
    previousId = event.id
    return true
  })) return false
  if (value.holdout.status === 'UNSEEN') return true
  if (!isText(value.holdout.taskId) || !Number.isSafeInteger(value.holdout.version)
      || !isTime(value.holdout.claimedAtMs)) return false
  if (value.holdout.claimId !== undefined && value.holdout.claimId !== null
      && (!Number.isSafeInteger(value.holdout.claimId) || value.holdout.claimId <= 0)) return false
  if (value.holdout.dataset !== undefined && value.holdout.dataset !== OUT_OF_SAMPLE_DATASET) return false
  if (value.holdout.instId !== undefined && value.holdout.instId !== value.plan.instId) return false
  if (value.holdout.bar !== undefined && value.holdout.bar !== value.plan.bar) return false
  if (value.holdout.intervalMs !== undefined
      && value.holdout.intervalMs !== millisByBar[value.plan.bar]) return false
  if (value.holdout.windowStartMs !== undefined
      && value.holdout.windowStartMs !== value.plan.holdoutStartMs) return false
  if (value.holdout.windowEndMs !== undefined
      && value.holdout.windowEndMs !== value.plan.holdoutEndMs) return false
  if (value.holdout.observationType !== undefined
      && value.holdout.observationType !== value.plan.observationType) return false
  if (value.holdout.retryable !== undefined && typeof value.holdout.retryable !== 'boolean') return false
  if (value.holdout.openedAtMs !== undefined && value.holdout.openedAtMs !== null
      && !isTime(value.holdout.openedAtMs)) return false
  if (value.holdout.leaseExpiresAtMs !== undefined && value.holdout.leaseExpiresAtMs !== null
      && !isTime(value.holdout.leaseExpiresAtMs)) return false
  if (value.holdout.status === 'WAITING_FOR_DATA') {
    return value.holdout.retryable !== false
      && (value.holdout.result === undefined || value.holdout.result === null)
      && optionalDigest(value.holdout.inputDigest) && optionalDigest(value.holdout.resultDigest)
  }
  if (['CLAIMED', 'OPENED'].includes(value.holdout.status)) {
    return value.holdout.result === undefined || value.holdout.result === null
  }
  if (['FAILED_CONSUMED', 'INTERRUPTED', 'OVERLAP_BLOCKED'].includes(value.holdout.status)) {
    return value.holdout.result === undefined || value.holdout.result === null
  }
  if (value.holdout.status === 'COMPLETED') {
    if (!isDigest(value.holdout.inputDigest) || !isDigest(value.holdout.resultDigest)) return false
    if (value.holdout.taskId === value.taskId) {
      const result = value.holdout.result
      if (!result || result.mode !== 'holdout' || result.status !== 'COMPLETED'
          || result.algorithmVersion !== OUT_OF_SAMPLE_ALGORITHM
          || result.evidenceVersion !== OUT_OF_SAMPLE_EVIDENCE
          || result.executionLockDigest !== value.plan.executionLockDigest
          || result.planDigest !== value.planDigest || result.holdoutKey !== value.holdoutKey
          || result.inputDigest !== value.holdout.inputDigest
          || (result.holdout?.observationType !== undefined
            && result.holdout.observationType !== value.plan.observationType)
          || result.holdout?.independent !== true) return false
    }
  }
  return true
}

export function validOutOfSampleList(value) {
  return value && typeof value.enabled === 'boolean' && Array.isArray(value.tasks)
    && value.tasks.every(validOutOfSampleSnapshot)
}

export function canRunOutOfSample(snapshot, candidatesValid = true) {
  return validOutOfSampleSnapshot(snapshot) && snapshot.taskEnabled === true
    && !['RUNNING', 'NEEDS_PLAN_REBUILD', 'INTERRUPTED'].includes(snapshot.status)
    && candidatesValid === true
}

export function canRevealOutOfSample(snapshot) {
  if (!validOutOfSampleSnapshot(snapshot) || snapshot.taskEnabled !== true
      || !['READY_FOR_HOLDOUT', 'WAITING_FOR_DATA'].includes(snapshot.status)
      || !['UNSEEN', 'WAITING_FOR_DATA'].includes(snapshot.holdout.status)
      || snapshot.holdout.retryable === false) return false
  const latest = snapshot.versions.at(-1)
  return latest?.status === 'READY_FOR_HOLDOUT' && latest.result?.holdout?.state === 'SEALED'
}

export function percent(value) {
  return typeof value === 'number' && Number.isFinite(value)
    ? `${value > 0 ? '+' : ''}${value.toLocaleString('en-US', { maximumFractionDigits: 4 })}%` : '—'
}

export function timestamp(value) {
  if (!Number.isFinite(value)) return '—'
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  }).format(new Date(value))
}

export function digestShort(value) {
  return typeof value === 'string' && value.length >= 16 ? `${value.slice(0, 12)}…${value.slice(-6)}` : '—'
}

export function observationTypeLabel(value) {
  return outOfSampleObservationLabels[value] || '未知观察类型'
}

export function holdoutDisposition(snapshot) {
  if (snapshot.viewDisposition === 'REPEATED_CACHED_VIEW') {
    return '重复查看首次缓存的已得出结论；该窗口不是新的独立样本。'
  }
  if (snapshot.viewDisposition === 'NEEDS_PLAN_REBUILD_CONSUMED') {
    return '打开样本后发现规格或代码版本变化，需要重建计划；本次窗口已永久消耗。'
  }
  if (snapshot.holdout.status === 'COMPLETED') {
    return snapshot.viewDisposition === 'FIRST_INDEPENDENT_VIEW'
      ? '首次独立查看已完成并得出结论；该窗口已永久记入查看日志。'
      : '该窗口已经查看并得出结论，不能重标为独立新样本。'
  }
  if (snapshot.holdout.status === 'WAITING_FOR_DATA') {
    return '保留期数据尚未备齐，未打开任何留出数据；取得完整数据后可用原版本重试。'
  }
  if (snapshot.holdout.status === 'CLAIMED') {
    return '保留期已原子预占，尚未确认是否打开；期间不能作为独立新样本。'
  }
  if (snapshot.holdout.status === 'OPENED') {
    return '保留期已打开并进入计算；即使失败或中断，该窗口也不可重新独立使用。'
  }
  if (snapshot.holdout.status === 'FAILED_CONSUMED') {
    if (snapshot.status === 'NEEDS_PLAN_REBUILD') {
      return '打开样本后发现规格或代码版本变化，需要重建计划；本次窗口已永久消耗。'
    }
    return '已打开样本但未得出结论，窗口已永久消耗；如需结果必须取得新样本。'
  }
  if (snapshot.holdout.status === 'INTERRUPTED') {
    return '进程在保留期查看期间中断，无法证明未打开数据；窗口已永久消耗，不能同版重试。'
  }
  if (snapshot.holdout.status === 'OVERLAP_BLOCKED') {
    return '同一研究数据范围内的相交保留期已被其他查看揭示或占用，拒绝独立标记。'
  }
  if (snapshot.status === 'NEEDS_PLAN_REBUILD' || snapshot.viewDisposition === 'NEEDS_PLAN_REBUILD') {
    return '合约规格、算法或策略代码版本已变化，需要重建计划；不能更新本次摘要继续。'
  }
  return '最终保留期保持封存；只有显式确认后才会读取。'
}
