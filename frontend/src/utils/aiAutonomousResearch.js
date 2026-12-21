export const AI_AUTONOMOUS_API_ROOT = '/quant/autonomous-research'

export const AI_TASK_LABELS = Object.freeze({
  23: '历史回测',
  24: '因子自动挖掘',
  25: '多因子融合',
  26: '样本外验证',
  27: '策略竞争',
})

export const AI_RUN_STATUS_LABELS = Object.freeze({
  QUEUED: '排队中',
  RUNNING: '执行中',
  VALIDATING: '规则校验',
  EXECUTING: '研究执行',
  WAITING: '等待依赖',
  COMPLETED: '已完成',
  CANDIDATE: '研究候选',
  ELIMINATED: '已淘汰',
  FAILED: '失败',
  BLOCKED: '已阻塞',
  CANCELLED: '已取消',
})

export const AI_TASK_STATUS_LABELS = Object.freeze({
  QUEUED: '排队中',
  PENDING: '等待中',
  WAITING: '等待依赖',
  RUNNING: '执行中',
  COMPLETED: '已完成',
  CANDIDATE: '候选',
  ELIMINATED: '已淘汰',
  FAILED: '失败',
  BLOCKED: '已阻塞',
  SKIPPED: '已跳过',
  CANCELLED: '已取消',
})

export const AI_DECISION_LABELS = Object.freeze({
  CANDIDATE: '进入研究候选',
  ELIMINATED: '淘汰',
  REJECTED: '规则拒绝',
  FAILED: '执行失败',
  IN_PROGRESS: '进行中',
  PENDING: '等待结论',
})

const STATUS_PATH = `${AI_AUTONOMOUS_API_ROOT}/status`
const RUNS_PATH = `${AI_AUTONOMOUS_API_ROOT}/runs`
const MAX_TEXT = 4000
const MAX_TIMELINE_EVENTS = 500
const MAX_TASKS = 64
const MAX_RUNS = 100
const SAFE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/
const SAFE_CODE = /^[A-Z][A-Z0-9_]{0,39}$/
const SAFE_HASH = /^(?:sha256:)?[a-f0-9]{16,128}$/i

export class AiAutonomousResearchSchemaError extends Error {
  constructor(message) {
    super(message)
    this.name = 'AiAutonomousResearchSchemaError'
  }
}

function fail(message) {
  throw new AiAutonomousResearchSchemaError(message)
}

function object(value, field) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    fail(`${field} must be an object`)
  }
  return value
}

function boolean(value, field, fallback) {
  if (value === undefined && fallback !== undefined) return fallback
  if (typeof value !== 'boolean') fail(`${field} must be a boolean`)
  return value
}

function text(value, field, options = {}) {
  const { required = false, max = 240, fallback = null } = options
  if (value === undefined || value === null) {
    if (required) fail(`${field} is required`)
    return fallback
  }
  if (typeof value !== 'string') fail(`${field} must be text`)
  const normalized = value.trim()
  if (required && normalized === '') fail(`${field} is required`)
  if (normalized.length > max) fail(`${field} exceeds ${max} characters`)
  for (let index = 0; index < normalized.length; index += 1) {
    const code = normalized.charCodeAt(index)
    if ((code < 32 && code !== 9 && code !== 10) || code === 127) {
      fail(`${field} contains unsupported control characters`)
    }
  }
  return normalized
}

function identifier(value, field, options = {}) {
  const { required = true, fallback = null } = options
  if (value === undefined || value === null || value === '') {
    if (required) fail(`${field} is required`)
    return fallback
  }
  if (typeof value !== 'string' || !SAFE_ID.test(value)) {
    fail(`${field} has an invalid identifier`)
  }
  return value
}

function code(value, field, options = {}) {
  const { required = true, fallback = null } = options
  if (value === undefined || value === null || value === '') {
    if (required) fail(`${field} is required`)
    return fallback
  }
  if (typeof value !== 'string') fail(`${field} must be a status code`)
  const normalized = value.trim().toUpperCase()
  if (!SAFE_CODE.test(normalized)) fail(`${field} has an invalid status code`)
  return normalized
}

function timestamp(value, field, required = false) {
  if (value === undefined || value === null) {
    if (required) fail(`${field} is required`)
    return null
  }
  if (typeof value !== 'string') fail(`${field} must be an ISO-8601 timestamp`)
  const millis = Date.parse(value)
  if (!Number.isFinite(millis)) fail(`${field} must be an ISO-8601 timestamp`)
  return new Date(millis).toISOString()
}

function finiteNumber(value, field, options = {}) {
  const { nullable = false, minimum = null, integer = false } = options
  if (value === undefined || value === null) {
    if (nullable) return null
    fail(`${field} is required`)
  }
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    fail(`${field} must be a finite number`)
  }
  if (integer && !Number.isInteger(value)) fail(`${field} must be an integer`)
  if (minimum !== null && value < minimum) fail(`${field} must be at least ${minimum}`)
  return value
}

function hash(value, field, options = {}) {
  const { required = false } = options
  if (value === undefined || value === null || value === '') {
    if (required) fail(`${field} is required`)
    return null
  }
  if (typeof value !== 'string' || !SAFE_HASH.test(value.trim())) {
    fail(`${field} has an invalid digest`)
  }
  return value.trim()
}

function textList(value, field, options = {}) {
  const { maxItems = 24, maxLength = 500 } = options
  if (value === undefined || value === null) return []
  if (!Array.isArray(value) || value.length > maxItems) {
    fail(`${field} must be an array with at most ${maxItems} entries`)
  }
  return value.map((item, index) => text(item, `${field}[${index}]`, {
    required: true,
    max: maxLength,
  }))
}

function idList(value, field, options = {}) {
  const { maxItems = 32 } = options
  if (value === undefined || value === null) return []
  if (!Array.isArray(value) || value.length > maxItems) {
    fail(`${field} must be an array with at most ${maxItems} entries`)
  }
  return value.map((item, index) => identifier(item, `${field}[${index}]`))
}

function normalizePermissions(raw) {
  const source = object(raw, 'permissions')
  const normalized = {}
  for (const key of ['orders', 'live', 'strategyActivation', 'aiOverride']) {
    if (source[key] !== false) fail(`permissions.${key} must remain false`)
    normalized[key] = false
  }
  return normalized
}

function normalizeBudget(raw, field) {
  const source = object(raw, field)
  return {
    dailyLimitUsd: finiteNumber(source.dailyLimitUsd, `${field}.dailyLimitUsd`, {
      nullable: true,
      minimum: 0,
    }),
    spentTodayUsd: finiteNumber(source.spentTodayUsd, `${field}.spentTodayUsd`, {
      nullable: true,
      minimum: 0,
    }),
    remainingUsd: finiteNumber(source.remainingUsd, `${field}.remainingUsd`, {
      nullable: true,
    }),
    blocked: boolean(source.blocked, `${field}.blocked`),
  }
}

function normalizeUsage(raw) {
  if (raw === undefined || raw === null) return null
  const source = object(raw, 'budget.usage')
  return {
    inputTokens: finiteNumber(source.inputTokens, 'budget.usage.inputTokens', {
      nullable: true,
      minimum: 0,
      integer: true,
    }),
    outputTokens: finiteNumber(source.outputTokens, 'budget.usage.outputTokens', {
      nullable: true,
      minimum: 0,
      integer: true,
    }),
    totalTokens: finiteNumber(source.totalTokens, 'budget.usage.totalTokens', {
      nullable: true,
      minimum: 0,
      integer: true,
    }),
    estimatedCostUsd: finiteNumber(source.estimatedCostUsd, 'budget.usage.estimatedCostUsd', {
      nullable: true,
      minimum: 0,
    }),
    actualCostUsd: finiteNumber(source.actualCostUsd, 'budget.usage.actualCostUsd', {
      nullable: true,
      minimum: 0,
    }),
  }
}

export function normalizeAiResearchStatus(raw) {
  const source = object(raw, 'status')
  return {
    schemaVersion: text(source.schemaVersion, 'schemaVersion', { max: 80 }),
    enabled: boolean(source.enabled, 'enabled'),
    scheduleEnabled: boolean(source.scheduleEnabled, 'scheduleEnabled'),
    providerConfigured: boolean(source.providerConfigured, 'providerConfigured'),
    validatorConfigured: boolean(source.validatorConfigured, 'validatorConfigured', false),
    researchJobsConfigured: boolean(source.researchJobsConfigured, 'researchJobsConfigured', false),
    scheduleIntervalMinutes: finiteNumber(
      source.scheduleIntervalMinutes,
      'scheduleIntervalMinutes',
      { nullable: true, minimum: 1, integer: true },
    ),
    maxCostPerRunUsd: finiteNumber(source.maxCostPerRunUsd, 'maxCostPerRunUsd', {
      nullable: true,
      minimum: 0,
    }),
    lastRunAt: timestamp(source.lastRunAt, 'lastRunAt'),
    nextRunAt: timestamp(source.nextRunAt, 'nextRunAt'),
    activeRunId: identifier(source.activeRunId, 'activeRunId', {
      required: false,
      fallback: null,
    }),
    reason: text(source.reason, 'reason', { max: 500 }),
    budget: normalizeBudget(source.budget, 'budget'),
    permissions: normalizePermissions(source.permissions),
  }
}

function normalizeSource(raw) {
  if (raw === undefined || raw === null) return null
  const source = object(raw, 'proposal.source')
  return {
    provider: text(source.provider, 'proposal.source.provider', { max: 120 }),
    model: text(source.model, 'proposal.source.model', { max: 160 }),
    adapter: text(source.adapter, 'proposal.source.adapter', { max: 120 }),
  }
}

function normalizeProposal(raw, fallbackHash) {
  const source = object(raw, 'proposal')
  return {
    proposalId: identifier(source.proposalId, 'proposal.proposalId', {
      required: false,
      fallback: null,
    }),
    proposalHash: hash(source.proposalHash ?? fallbackHash, 'proposalHash'),
    title: text(source.title, 'proposal.title', { max: 160 }),
    hypothesis: text(source.hypothesis, 'proposal.hypothesis', { max: MAX_TEXT }),
    mechanism: text(source.mechanism, 'proposal.mechanism', { max: MAX_TEXT }),
    symbols: (() => {
      if (source.symbols === undefined || source.symbols === null) return []
      if (!Array.isArray(source.symbols) || source.symbols.length > 16) {
        fail('proposal.symbols must be an array with at most 16 entries')
      }
      return source.symbols.map((item, index) => text(item, `proposal.symbols[${index}]`, {
        required: true,
        max: 40,
      }))
    })(),
    timeframe: text(source.timeframe, 'proposal.timeframe', { max: 40 }),
    direction: text(source.direction, 'proposal.direction', { max: 40 }),
    ruleStatus: code(source.ruleStatus, 'proposal.ruleStatus', {
      required: false,
      fallback: null,
    }),
    rejectionReasons: textList(source.rejectionReasons, 'proposal.rejectionReasons'),
    source: normalizeSource(source.source),
  }
}

function normalizeRuleCheck(raw) {
  if (raw === undefined || raw === null) return null
  const source = object(raw, 'ruleCheck')
  return {
    status: code(source.status, 'ruleCheck.status', { required: false, fallback: null }),
    rejectionReasons: textList(source.rejectionReasons, 'ruleCheck.rejectionReasons'),
  }
}

function normalizeAdmission(raw) {
  if (raw === undefined || raw === null) return null
  const source = object(raw, 'admission')
  return {
    status: code(source.status, 'admission.status', { required: false, fallback: null }),
    allowed: boolean(source.allowed, 'admission.allowed', false),
    reasons: textList(source.reasons ?? source.rejectionReasons, 'admission.reasons'),
    summary: text(source.summary, 'admission.summary', { max: 1000 }),
  }
}

function normalizeTask(raw, index) {
  const field = `tasks[${index}]`
  const source = object(raw, field)
  const itemNumber = finiteNumber(source.itemNumber, `${field}.itemNumber`, {
    minimum: 23,
    integer: true,
  })
  if (itemNumber > 27) fail(`${field}.itemNumber must be between 23 and 27`)
  return {
    taskId: identifier(source.taskId, `${field}.taskId`),
    parentTaskId: identifier(source.parentTaskId, `${field}.parentTaskId`, {
      required: false,
      fallback: null,
    }),
    rootTaskId: identifier(source.rootTaskId, `${field}.rootTaskId`, {
      required: false,
      fallback: null,
    }),
    itemNumber,
    taskType: text(source.taskType, `${field}.taskType`, { max: 80 }),
    status: code(source.status, `${field}.status`),
    dependsOn: idList(source.dependsOn, `${field}.dependsOn`),
    resourceUnits: finiteNumber(source.resourceUnits, `${field}.resourceUnits`, {
      nullable: true,
      minimum: 0,
    }),
    tokens: finiteNumber(source.tokens, `${field}.tokens`, {
      nullable: true,
      minimum: 0,
      integer: true,
    }),
    costUsd: finiteNumber(source.costUsd, `${field}.costUsd`, {
      nullable: true,
      minimum: 0,
    }),
    failureReason: text(source.failureReason, `${field}.failureReason`, { max: 1000 }),
    failureCode: code(source.failureCode, `${field}.failureCode`, {
      required: false,
      fallback: null,
    }),
    failureMessage: text(source.failureMessage, `${field}.failureMessage`, { max: 1000 }),
    eliminationReason: text(source.eliminationReason, `${field}.eliminationReason`, { max: 1000 }),
    candidateConclusion: text(
      source.candidateConclusion ?? source.conclusion,
      `${field}.candidateConclusion`,
      { max: 1000 },
    ),
    admission: normalizeAdmission(source.admission),
    startedAt: timestamp(source.startedAt, `${field}.startedAt`),
    completedAt: timestamp(source.completedAt, `${field}.completedAt`),
    nextPollAt: timestamp(source.nextPollAt, `${field}.nextPollAt`),
    deadlineAt: timestamp(source.deadlineAt, `${field}.deadlineAt`),
  }
}

function normalizePayload(raw) {
  if (raw === undefined || raw === null) return null
  if (typeof raw !== 'object') fail('events.payload must be an object or array')
  let serialized
  try {
    serialized = JSON.stringify(raw)
  } catch {
    fail('events.payload must be JSON serializable')
  }
  if (serialized.length > 8192) fail('events.payload exceeds 8192 characters')
  const source = Array.isArray(raw) ? {} : raw
  return {
    status: text(source.status, 'events.payload.status', { max: 80 }),
    summary: text(source.summary, 'events.payload.summary', { max: 1000 }),
    taskId: identifier(source.taskId, 'events.payload.taskId', {
      required: false,
      fallback: null,
    }),
    resourceUnits: finiteNumber(source.resourceUnits, 'events.payload.resourceUnits', {
      nullable: true,
      minimum: 0,
    }),
    costUsd: finiteNumber(source.costUsd, 'events.payload.costUsd', {
      nullable: true,
      minimum: 0,
    }),
  }
}

function normalizeEvent(raw, index) {
  const field = `events[${index}]`
  const source = object(raw, field)
  return {
    sequence: finiteNumber(source.sequence, `${field}.sequence`, {
      minimum: 0,
      integer: true,
    }),
    at: timestamp(source.at, `${field}.at`, true),
    type: text(source.type, `${field}.type`, { required: true, max: 80 }),
    taskId: identifier(source.taskId, `${field}.taskId`, {
      required: false,
      fallback: null,
    }),
    message: text(source.message, `${field}.message`, { max: 2000 }),
    payload: normalizePayload(source.payload),
  }
}

function normalizedEvents(raw) {
  if (raw === undefined || raw === null) return []
  if (!Array.isArray(raw) || raw.length > MAX_TIMELINE_EVENTS) {
    fail(`events must be an array with at most ${MAX_TIMELINE_EVENTS} entries`)
  }
  const bySequence = new Map()
  raw.forEach((item, index) => {
    const event = normalizeEvent(item, index)
    const prior = bySequence.get(event.sequence)
    if (prior && JSON.stringify(prior) !== JSON.stringify(event)) {
      fail(`events contains conflicting duplicate sequence ${event.sequence}`)
    }
    bySequence.set(event.sequence, event)
  })
  return [...bySequence.values()].sort((left, right) => left.sequence - right.sequence)
}

function normalizeDecision(raw) {
  if (raw === undefined || raw === null) return null
  const source = object(raw, 'decision')
  return {
    outcome: code(source.outcome, 'decision.outcome', { required: false, fallback: null }),
    summary: text(source.summary, 'decision.summary', { max: 1200 }),
    reasons: textList(source.reasons, 'decision.reasons'),
  }
}

function normalizeRunBudget(raw) {
  if (raw === undefined || raw === null) return null
  const source = object(raw, 'budget')
  return {
    reservedUsd: finiteNumber(source.reservedUsd, 'budget.reservedUsd', {
      nullable: true,
      minimum: 0,
    }),
    actualCostUsd: finiteNumber(source.actualCostUsd, 'budget.actualCostUsd', {
      nullable: true,
      minimum: 0,
    }),
    costKnown: boolean(source.costKnown, 'budget.costKnown', false),
    blocked: boolean(source.blocked, 'budget.blocked', false),
    modelCallId: identifier(source.modelCallId, 'budget.modelCallId', {
      required: false,
      fallback: null,
    }),
    usage: normalizeUsage(source.usage),
  }
}

export function normalizeAiResearchRun(raw) {
  const source = object(raw, 'run')
  const tasks = source.tasks === undefined || source.tasks === null ? [] : source.tasks
  if (!Array.isArray(tasks) || tasks.length > MAX_TASKS) {
    fail(`tasks must be an array with at most ${MAX_TASKS} entries`)
  }
  const proposal = normalizeProposal(source.proposal, source.proposalHash)
  const ruleCheck = normalizeRuleCheck(source.ruleCheck)
  const rejectionReasons = [
    ...proposal.rejectionReasons,
    ...(ruleCheck?.rejectionReasons ?? []),
    ...textList(source.rejectionReasons, 'rejectionReasons'),
  ].filter((item, index, values) => values.indexOf(item) === index)
  return {
    runId: identifier(source.runId, 'runId'),
    rootTaskId: identifier(source.rootTaskId, 'rootTaskId', {
      required: false,
      fallback: null,
    }),
    parentTaskId: identifier(source.parentTaskId, 'parentTaskId', {
      required: false,
      fallback: null,
    }),
    requestId: identifier(source.requestId, 'requestId', {
      required: false,
      fallback: null,
    }),
    status: code(source.status, 'status'),
    createdAt: timestamp(source.createdAt, 'createdAt', true),
    startedAt: timestamp(source.startedAt, 'startedAt'),
    completedAt: timestamp(source.completedAt, 'completedAt'),
    proposalHash: proposal.proposalHash,
    proposal,
    ruleCheck,
    rejectionReasons,
    tasks: tasks.map(normalizeTask),
    events: normalizedEvents(source.events),
    decision: normalizeDecision(source.decision),
    budget: normalizeRunBudget(source.budget),
  }
}

export function normalizeAiResearchRunList(raw) {
  const source = Array.isArray(raw) ? { items: raw } : object(raw, 'runs')
  const items = source.items ?? source.runs
  if (!Array.isArray(items) || items.length > MAX_RUNS) {
    fail(`runs must be an array with at most ${MAX_RUNS} entries`)
  }
  const byId = new Map()
  for (const item of items) {
    const run = normalizeAiResearchRun(item)
    const prior = byId.get(run.runId)
    if (prior && JSON.stringify(prior) !== JSON.stringify(run)) {
      fail(`runs contains conflicting duplicate runId ${run.runId}`)
    }
    byId.set(run.runId, run)
  }
  const total = source.total === undefined
    ? byId.size
    : finiteNumber(source.total, 'runs.total', { minimum: 0, integer: true })
  return { items: [...byId.values()], total }
}

function normalizeRunResponse(raw) {
  const source = object(raw, 'runResponse')
  return normalizeAiResearchRun(source.run ?? source)
}

export function initialAiAutonomousState() {
  return {
    status: null,
    runs: [],
    total: 0,
    selectedRunId: '',
    run: null,
    loading: true,
    refreshing: false,
    submitting: false,
    submitLocked: false,
    error: '',
    notice: '',
    stale: false,
    lastUpdatedAt: null,
  }
}

export function isSafeAiResearchId(value) {
  return typeof value === 'string' && SAFE_ID.test(value)
}

export function aiResearchRunsPath(limit = 20) {
  const bounded = Math.max(1, Math.min(MAX_RUNS, Math.trunc(limit)))
  return `${RUNS_PATH}?limit=${bounded}`
}

export function aiResearchRunPath(runId) {
  if (!isSafeAiResearchId(runId)) fail('runId has an invalid identifier')
  return `${RUNS_PATH}/${encodeURIComponent(runId)}`
}

function responseBody(response) {
  if (
    response !== null
    && typeof response === 'object'
    && Object.hasOwn(response, 'data')
    && Object.keys(response).every(key => ['data', 'status', 'statusText', 'headers', 'config', 'request'].includes(key))
  ) {
    return response.data
  }
  return response
}

function requestStatus(error) {
  const status = error?.response?.status
  return typeof status === 'number' && Number.isInteger(status) ? status : null
}

function requestDetail(error) {
  const detail = error?.response?.data?.detail
  if (typeof detail !== 'string') return ''
  const normalized = detail.trim()
  if (!normalized || normalized.length > 240) return ''
  for (let index = 0; index < normalized.length; index += 1) {
    const code = normalized.charCodeAt(index)
    if ((code < 32 && code !== 9 && code !== 10) || code === 127) return ''
  }
  return normalized
}

function readError(error, fallback) {
  if (error instanceof AiAutonomousResearchSchemaError) {
    return `${fallback}：响应字段校验失败。`
  }
  const status = requestStatus(error)
  if (status === 401) return '登录会话已失效，请重新登录。'
  if (status === 403) return '当前账号无权读取 AI 自主研究。'
  const detail = requestDetail(error)
  return detail ? `${fallback}：${detail}` : fallback
}

function writeError(error) {
  const status = requestStatus(error)
  if (status === 401) return '登录会话已失效，提交结果未知；请登录后核对现有轮次，系统不会自动重放。'
  if (status === 403) return '当前账号无权发起 AI 自主研究；未执行任何重试。'
  const detail = requestDetail(error)
  return detail
    ? `提交结果未知或未完成：${detail}。系统不会自动重放。`
    : '提交结果未知或未完成；请核对现有轮次，系统不会自动重放。'
}

export function createAiRequestId() {
  const cryptoValue = globalThis.crypto
  if (cryptoValue && typeof cryptoValue.randomUUID === 'function') {
    return `ai-${cryptoValue.randomUUID()}`
  }
  const random = Math.random().toString(16).slice(2, 12)
  return `ai-${Date.now()}-${random}`
}

export function aiBudgetBlocked(status) {
  if (!status) return true
  const budget = status.budget
  if (budget.blocked) return true
  if (budget.dailyLimitUsd === 0) return true
  return budget.remainingUsd !== null && budget.remainingUsd <= 0
}

export function aiSubmitBlockReason(state) {
  if (state.submitting) return '正在提交本轮请求。'
  if (state.submitLocked) return '本轮已提交，请刷新页面后再发起新一轮。'
  if (!state.status) return '尚未读取服务状态。'
  if (!state.status.enabled) return state.status.reason || 'AI 自主研究已禁用。'
  if (!state.status.providerConfigured) return 'AI 供应商尚未配置。'
  if (!state.status.validatorConfigured) return '提案规则校验器尚未配置。'
  if (!state.status.researchJobsConfigured) return '23–27 研究任务执行器尚未配置。'
  if (!state.status.budget.blocked && state.status.budget.dailyLimitUsd === 0) return '每日 AI 预算为零。'
  if (!state.status.budget.blocked && state.status.budget.remainingUsd !== null && state.status.budget.remainingUsd <= 0) {
    return '今日 AI 预算已用尽。'
  }
  if (state.status.budget.blocked) return '预算已阻塞，不能发起新请求。'
  return ''
}

export function canSubmitAiAutonomousRun(state) {
  return Boolean(state.status) && aiSubmitBlockReason(state) === ''
}

export function createAiAutonomousController(options) {
  const {
    client,
    onState = () => {},
    pollIntervalMs = 5000,
    setIntervalImpl = globalThis.setInterval,
    clearIntervalImpl = globalThis.clearInterval,
    AbortControllerImpl = globalThis.AbortController,
    now = Date.now,
    requestIdFactory = createAiRequestId,
  } = options
  if (!client || typeof client.get !== 'function' || typeof client.post !== 'function') {
    throw new TypeError('client with get and post is required')
  }
  if (typeof AbortControllerImpl !== 'function') throw new TypeError('AbortController is required')

  let state = initialAiAutonomousState()
  let running = false
  let intervalHandle = null
  let generation = 0
  let activeRefresh = null
  let activeRefreshController = null
  let activeDetailController = null
  let activeWriteController = null
  let detailSequence = 0

  const emit = () => onState({ ...state, runs: [...state.runs] })
  const update = patch => {
    state = { ...state, ...patch }
    emit()
  }
  const aborted = controller => controller?.signal?.aborted === true
  const currentGeneration = captured => captured === generation

  async function performRefresh() {
    if (activeRefresh) return activeRefresh
    const capturedGeneration = generation
    const controller = new AbortControllerImpl()
    activeRefreshController = controller
    const selectedRunId = state.selectedRunId
    update({ refreshing: true, loading: state.status === null && state.runs.length === 0 })

    const read = path => Promise.resolve()
      .then(() => client.get(path, { signal: controller.signal }))
      .then(responseBody)

    let task
    task = (async () => {
      const requests = [
        read(STATUS_PATH),
        read(aiResearchRunsPath(20)),
        selectedRunId ? read(aiResearchRunPath(selectedRunId)) : Promise.resolve(null),
      ]
      const [statusResult, runsResult, detailResult] = await Promise.allSettled(requests)
      if (aborted(controller) || !currentGeneration(capturedGeneration)) return

      const errors = []
      let succeeded = 0
      let nextStatus = state.status
      let nextRuns = state.runs
      let nextTotal = state.total
      let nextRun = state.run

      if (statusResult.status === 'fulfilled') {
        try {
          nextStatus = normalizeAiResearchStatus(statusResult.value)
          succeeded += 1
        } catch (error) {
          errors.push(readError(error, '读取 AI 服务状态失败'))
        }
      } else {
        errors.push(readError(statusResult.reason, '读取 AI 服务状态失败，已保留上次结果'))
      }

      if (runsResult.status === 'fulfilled') {
        try {
          const normalized = normalizeAiResearchRunList(runsResult.value)
          nextRuns = normalized.items
          nextTotal = normalized.total
          succeeded += 1
        } catch (error) {
          errors.push(readError(error, '读取研究轮次失败'))
        }
      } else {
        errors.push(readError(runsResult.reason, '读取研究轮次失败，已保留上次结果'))
      }

      const selectionStillCurrent = state.selectedRunId === selectedRunId
      if (selectedRunId && selectionStillCurrent) {
        if (detailResult.status === 'fulfilled') {
          try {
            nextRun = normalizeAiResearchRun(detailResult.value)
            succeeded += 1
          } catch (error) {
            errors.push(readError(error, '读取轮次详情失败'))
          }
        } else {
          errors.push(readError(detailResult.reason, '读取轮次详情失败，已保留上次结果'))
        }
      }

      if (!currentGeneration(capturedGeneration)) return
      const expectedSuccesses = selectedRunId && selectionStillCurrent ? 3 : 2
      const fullSuccess = succeeded === expectedSuccesses
      update({
        status: nextStatus,
        runs: nextRuns,
        total: nextTotal,
        run: selectionStillCurrent ? nextRun : state.run,
        refreshing: false,
        loading: false,
        stale: state.lastUpdatedAt !== null && !fullSuccess,
        error: errors.join(' '),
        lastUpdatedAt: succeeded > 0 ? new Date(now()).toISOString() : state.lastUpdatedAt,
      })
    })().catch(error => {
      if (aborted(controller) || !currentGeneration(capturedGeneration)) return
      update({
        refreshing: false,
        loading: false,
        stale: state.lastUpdatedAt !== null,
        error: readError(error, '读取 AI 自主研究失败，已保留上次结果'),
      })
    }).finally(() => {
      if (activeRefreshController === controller) activeRefreshController = null
      if (activeRefresh === task) activeRefresh = null
    })
    activeRefresh = task
    return activeRefresh
  }

  async function refreshDetail(runId) {
    const capturedGeneration = generation
    const capturedSequence = ++detailSequence
    activeDetailController?.abort()
    const controller = new AbortControllerImpl()
    activeDetailController = controller
    try {
      const response = await client.get(aiResearchRunPath(runId), { signal: controller.signal })
      if (
        aborted(controller)
        || !currentGeneration(capturedGeneration)
        || capturedSequence !== detailSequence
        || state.selectedRunId !== runId
      ) return null
      const run = normalizeAiResearchRun(responseBody(response))
      update({ run, error: '', stale: false })
      return run
    } catch (error) {
      if (
        aborted(controller)
        || !currentGeneration(capturedGeneration)
        || capturedSequence !== detailSequence
        || state.selectedRunId !== runId
      ) return null
      update({
        error: readError(error, '读取轮次详情失败'),
        stale: state.run !== null,
      })
      return null
    } finally {
      if (activeDetailController === controller) activeDetailController = null
    }
  }

  function selectRun(runId) {
    if (!isSafeAiResearchId(runId)) {
      update({ error: '轮次编号无效，未打开详情。' })
      return Promise.resolve(null)
    }
    update({ selectedRunId: runId, run: state.run?.runId === runId ? state.run : null, error: '' })
    return refreshDetail(runId)
  }

  async function runOnce() {
    if (!canSubmitAiAutonomousRun(state)) {
      return { accepted: false, reason: aiSubmitBlockReason(state) || '当前不可提交' }
    }
    const requestId = requestIdFactory()
    if (!isSafeAiResearchId(requestId)) {
      update({ error: '无法生成安全的幂等请求编号，未提交。', submitLocked: true })
      return { accepted: false, reason: 'invalid-request-id' }
    }
    const capturedGeneration = generation
    const controller = new AbortControllerImpl()
    activeWriteController = controller
    update({
      submitting: true,
      submitLocked: true,
      error: '',
      notice: '已提交一轮请求，等待服务端返回；不会自动重放。',
    })
    try {
      const response = await client.post(
        RUNS_PATH,
        { requestId },
        { signal: controller.signal },
      )
      if (!currentGeneration(capturedGeneration)) {
        return { accepted: false, reason: 'stopped', requestId }
      }
      const run = normalizeRunResponse(responseBody(response))
      const runs = [run, ...state.runs.filter(item => item.runId !== run.runId)]
        .slice(0, MAX_RUNS)
      update({
        submitting: false,
        run,
        selectedRunId: run.runId,
        runs,
        total: Math.max(state.total, runs.length),
        notice: `已创建轮次 ${run.runId}，后台将在无浏览器在线时继续执行。`,
        error: '',
        stale: false,
      })
      return { accepted: true, run, requestId }
    } catch (error) {
      if (aborted(controller) || !currentGeneration(capturedGeneration)) {
        update({
          submitting: false,
          notice: '请求已停止，提交结果未知；系统不会自动重放。',
        })
        return { accepted: false, reason: 'stopped', requestId }
      }
      update({
        submitting: false,
        notice: '提交结果未知，请先核对现有轮次；系统不会自动重放。',
        error: writeError(error),
      })
      return { accepted: false, reason: 'request-failed', requestId }
    } finally {
      if (activeWriteController === controller) activeWriteController = null
    }
  }

  function start(initialRunId = '') {
    if (running) return
    running = true
    generation += 1
    if (isSafeAiResearchId(initialRunId)) {
      state = { ...state, selectedRunId: initialRunId }
    } else if (initialRunId) {
      state = { ...state, error: '页面中的轮次编号无效。' }
    }
    update({ loading: state.status === null && state.runs.length === 0 })
    intervalHandle = setIntervalImpl(() => {
      void performRefresh()
    }, pollIntervalMs)
    void performRefresh()
  }

  function stop() {
    running = false
    generation += 1
    if (intervalHandle !== null) clearIntervalImpl(intervalHandle)
    intervalHandle = null
    activeRefreshController?.abort()
    activeDetailController?.abort()
    activeWriteController?.abort()
    activeRefreshController = null
    activeDetailController = null
    activeWriteController = null
    activeRefresh = null
    detailSequence += 1
    state = { ...state, refreshing: false, submitting: false, loading: false }
    emit()
  }

  return {
    start,
    stop,
    refresh: performRefresh,
    selectRun,
    refreshDetail,
    runOnce,
    snapshot: () => ({ ...state, runs: [...state.runs] }),
  }
}

export function aiRunStatusLabel(status) {
  return AI_RUN_STATUS_LABELS[status] || status || '未知状态'
}

export function aiTaskStatusLabel(status) {
  return AI_TASK_STATUS_LABELS[status] || status || '未知状态'
}

export function aiTaskLabel(itemNumber) {
  return AI_TASK_LABELS[itemNumber] || `${itemNumber}`
}

export function aiDecisionLabel(outcome) {
  if (['QUEUED', 'RUNNING', 'VALIDATING', 'EXECUTING', 'WAITING'].includes(outcome)) return '进行中'
  return AI_DECISION_LABELS[outcome] || outcome || '待定'
}

export function aiStatusTone(status) {
  if (['FAILED', 'BLOCKED'].includes(status)) return 'danger'
  if (['ELIMINATED', 'REJECTED', 'CANCELLED', 'SKIPPED'].includes(status)) return 'muted'
  if (['CANDIDATE', 'COMPLETED'].includes(status)) return 'good'
  if (['RUNNING', 'VALIDATING', 'EXECUTING'].includes(status)) return 'active'
  return 'neutral'
}

export function formatAiTime(value) {
  if (!value) return '—'
  const millis = Date.parse(value)
  if (!Number.isFinite(millis)) return '—'
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  }).format(new Date(millis))
}

export function formatAiUsd(value) {
  if (typeof value !== 'number' || !Number.isFinite(value)) return '未知'
  return `$${value.toFixed(4)}`
}

export function formatAiNumber(value) {
  if (typeof value !== 'number' || !Number.isFinite(value)) return '未知'
  return new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 4 }).format(value)
}

export function aiStatusMessage(status) {
  if (!status) return ''
  if (!status.enabled) {
    return status.reason || 'AI 自主研究已禁用；后台不会提出新提案，原有订单管理和风险保护不受影响。'
  }
  if (status.budget.blocked) return '预算已阻塞，不能发起新提案或研究任务。'
  if (!status.providerConfigured) return 'AI 供应商尚未配置，当前只能查看历史轮次。'
  if (!status.validatorConfigured) return '规则校验器尚未配置，提案不会进入研究任务。'
  if (!status.researchJobsConfigured) return '23–27 研究任务执行器尚未配置，当前不会提交子任务。'
  if (!status.scheduleEnabled) return '服务器自动调度已关闭；如其他上游均已就绪，仍可由操作员手动发起一轮。'
  return ''
}

export function aiRunConclusion(run) {
  if (!run) return null
  if (run.decision) {
    return {
      outcome: run.decision.outcome || run.status,
      summary: run.decision.summary,
      reasons: run.decision.reasons,
    }
  }
  if (run.rejectionReasons.length > 0) {
    return {
      outcome: 'REJECTED',
      summary: '提案未通过规则或准入校验。',
      reasons: run.rejectionReasons,
    }
  }
  return {
    outcome: run.status,
    summary: null,
    reasons: [],
  }
}

export function aiRunCost(run) {
  if (!run?.budget) return null
  if (typeof run.budget.actualCostUsd === 'number') return run.budget.actualCostUsd
  if (typeof run.budget.usage?.actualCostUsd === 'number') return run.budget.usage.actualCostUsd
  if (typeof run.budget.usage?.estimatedCostUsd === 'number') return run.budget.usage.estimatedCostUsd
  return null
}
