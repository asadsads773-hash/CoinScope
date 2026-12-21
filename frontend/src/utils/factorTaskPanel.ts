import type {
  FactorCandidate,
  FactorLeakageCheck,
  FactorTaskDetail,
  FactorTaskEvent,
  FactorTaskList,
  FactorTaskRequest,
  FactorTaskSchedule,
  FactorTaskStatus,
  FactorTaskSummary,
  FactorTrial,
  FactorTrialCategory,
  FactorTrialSegment,
} from '../types/factorTasks.ts'

export const FACTOR_TASK_STATUSES = [
  'QUEUED',
  'RUNNING',
  'COMPLETED',
  'FAILED',
  'CANCELLED',
  'DISABLED',
] as const

export const FACTOR_TASK_TERMINAL_STATUSES = [
  'COMPLETED',
  'FAILED',
  'CANCELLED',
  'DISABLED',
] as const

export const FACTOR_TASK_BUDGET_FAILURE_CODE = 'BUDGET_EXHAUSTED'
export const FACTOR_TASK_POLL_INTERVAL_MILLIS = 5000
export const FACTOR_TASK_SUBMIT_TIMEOUT_MILLIS = 20000
export const FACTOR_TASK_READ_TIMEOUT_MILLIS = 20000
export const FACTOR_SCAN_JOBS_PATH = '/quant/research/factor-scan/jobs'
export const FACTOR_SCAN_SCHEDULE_PATH = '/quant/research/factor-scan/schedule'

export interface FactorTaskRequestOptions {
  signal?: AbortSignal
  timeout?: number
  headers?: Record<string, string>
}

export interface FactorTaskTransportResponse {
  status: number
  data: unknown
}

export interface FactorTaskTransport {
  request(
    method: 'GET' | 'POST',
    path: string,
    body?: unknown,
    options?: FactorTaskRequestOptions,
  ): Promise<FactorTaskTransportResponse>
}

export interface FactorTaskPanelState {
  tasks: FactorTaskSummary[]
  schedule: FactorTaskSchedule
  detail: FactorTaskDetail | null
  selectedId: string | null
  loadingList: boolean
  loadingDetail: boolean
  submitting: boolean
  error: string
  actionError: string
  pendingSubmission: PendingFactorSubmission | null
}

export interface PendingFactorSubmission {
  idempotencyKey: string
  request: FactorTaskRequest
  createdAt: number
}

export interface FactorTaskSummaryCounts {
  total: number
  accepted: number
  eliminated: number
  failed: number
  timedOut: number
  budgetExhausted: number
  duplicate: number
  other: number
}

export interface FactorTaskPanelDependencies {
  transport: FactorTaskTransport
  now?: () => number
  randomKey?: () => string
  setTimeout?: (callback: () => void, delay: number) => ReturnType<typeof setTimeout>
  clearTimeout?: (handle: ReturnType<typeof setTimeout>) => void
  pollIntervalMillis?: number
  onStateChange?: (state: FactorTaskPanelState) => void
}

export interface FactorTaskPanelController {
  getState(): FactorTaskPanelState
  setActive(active: boolean): void
  loadList(): Promise<void>
  loadDetail(id: string | null): Promise<void>
  submit(request: FactorTaskRequest): Promise<FactorTaskSubmissionResult>
  cancel(id: string): Promise<boolean>
  disable(id: string): Promise<boolean>
  enable(id: string): Promise<boolean>
  setSchedule(enabled: boolean): Promise<boolean>
  resolvePending(): FactorTaskSummary | null
  reset(): void
  dispose(): void
}

export interface FactorTaskSubmissionResult {
  accepted: boolean
  taskId: string | null
  pending: boolean
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function optionalText(value: unknown, field: string): string | null {
  if (value === undefined || value === null) return null
  if (typeof value !== 'string') throw new Error(`${field} 必须是文本。`)
  return value
}

function optionalScalarText(value: unknown, field: string): string | null {
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) throw new Error(`${field} 必须是文本或有限数值。`)
    return String(value)
  }
  return optionalText(value, field)
}

function optionalNumber(value: unknown, field: string): number | null {
  if (value === undefined || value === null) return null
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    throw new Error(`${field} 必须是有限数值。`)
  }
  return value
}

function requiredText(value: unknown, field: string): string {
  const text = optionalText(value, field)
  if (text === null || text.trim() === '') throw new Error(`${field} 缺失。`)
  return text
}

function optionalBoolean(value: unknown, field: string): boolean | null {
  if (value === undefined || value === null) return null
  if (typeof value !== 'boolean') throw new Error(`${field} 必须是布尔值。`)
  return value
}

function optionalVersion(value: unknown, field: string): string | null {
  if (value === undefined || value === null) return null
  if (typeof value === 'string' && value.trim() !== '') return value
  if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  throw new Error(`${field} 必须是版本文本或数值。`)
}

function optionalRecord(value: unknown, field: string): Record<string, unknown> | null {
  if (value === undefined || value === null) return null
  if (!isRecord(value)) throw new Error(`${field} 必须是对象。`)
  return { ...value }
}

export function isFactorTaskStatus(value: unknown): value is FactorTaskStatus {
  return typeof value === 'string' && (FACTOR_TASK_STATUSES as readonly string[]).includes(value)
}

export function isTerminalFactorTaskStatus(status: FactorTaskStatus): boolean {
  return (FACTOR_TASK_TERMINAL_STATUSES as readonly string[]).includes(status)
}

export function isBudgetExhaustedTask(task: FactorTaskSummary): boolean {
  return (task.failureCode ?? '').toUpperCase() === FACTOR_TASK_BUDGET_FAILURE_CODE
}

export function isTerminalFactorTask(task: FactorTaskSummary): boolean {
  return isTerminalFactorTaskStatus(task.status) || isBudgetExhaustedTask(task)
}

export function factorTaskStatusLabel(status: FactorTaskStatus): string {
  return {
    QUEUED: '排队中',
    RUNNING: '运行中',
    COMPLETED: '已完成',
    FAILED: '失败',
    CANCELLED: '已取消',
    DISABLED: '已停用',
  }[status]
}

export function factorTaskTriggerLabel(triggerType: string): string {
  const value = triggerType.toUpperCase()
  if (value === 'SCHEDULE' || value === 'SCHEDULED' || value === 'CRON') return '定时触发'
  if (value === 'MANUAL' || value === 'USER') return '人工触发'
  return triggerType || '未知来源'
}

export function canCancelFactorTask(task: FactorTaskSummary): boolean {
  return task.status === 'RUNNING'
}

export function canDisableFactorTask(task: FactorTaskSummary): boolean {
  return task.status === 'QUEUED' && task.enabled !== false
}

export function canEnableFactorTask(task: FactorTaskSummary): boolean {
  return task.status === 'DISABLED' || (task.status === 'QUEUED' && task.enabled === false)
}

export function canToggleFactorSchedule(user: FactorTaskOperator | null): boolean {
  return canManageFactorTasks(user)
}

export function canManageFactorTasks(user: FactorTaskOperator | null): boolean {
  return user !== null && user.canTrade === true && user.readOnly !== true
}

export interface FactorTaskOperator {
  canTrade?: boolean
  readOnly?: boolean
}

export function classifyFactorTrial(status: string): FactorTrialCategory {
  const value = (status ?? '').toUpperCase()
  if (value.includes('BUDGET')) return 'BUDGET_EXHAUSTED'
  if (value.includes('TIMEOUT') || value.includes('TIMED_OUT')) return 'TIMEOUT'
  if (value.includes('DUPLICAT') || value.includes('REUSED')) return 'DUPLICATE'
  if (value.includes('FAIL') || value.includes('ERROR')) return 'FAILED'
  if (value.includes('ELIMINAT') || value.includes('REJECT')) return 'ELIMINATED'
  if (value.includes('ACCEPT') || value.includes('ADMIT') || value.includes('CANDIDAT')) return 'ACCEPTED'
  return 'OTHER'
}

export const FACTOR_TRIAL_CATEGORY_LABELS: Record<FactorTrialCategory, string> = {
  ACCEPTED: '候选',
  ELIMINATED: '已淘汰',
  FAILED: '失败',
  TIMEOUT: '超时',
  BUDGET_EXHAUSTED: '预算用尽',
  DUPLICATE: '重复复用',
  OTHER: '其他',
}

function normalizeTrialSegment(value: unknown, field: string): FactorTrialSegment | null {
  if (value === undefined || value === null) return null
  if (!isRecord(value)) throw new Error(`${field} 必须是对象。`)
  const costEvidence = optionalRecord(value.costEvidence, `${field}.costEvidence`)
  const sampleWindow = optionalRecord(value.sampleWindow, `${field}.sampleWindow`)
  if (costEvidence) {
    optionalNumber(costEvidence.totalSamples, `${field}.costEvidence.totalSamples`)
    optionalNumber(costEvidence.effectiveSamples, `${field}.costEvidence.effectiveSamples`)
    optionalRecord(costEvidence.bucketRule, `${field}.costEvidence.bucketRule`)
    optionalRecord(costEvidence.resultSummary, `${field}.costEvidence.resultSummary`)
    optionalText(costEvidence.resultSha256, `${field}.costEvidence.resultSha256`)
  }
  if (sampleWindow) {
    optionalNumber(sampleWindow.firstBarIndex, `${field}.sampleWindow.firstBarIndex`)
    optionalNumber(sampleWindow.lastBarIndex, `${field}.sampleWindow.lastBarIndex`)
    optionalNumber(sampleWindow.firstOutcomeAtMs, `${field}.sampleWindow.firstOutcomeAtMs`)
    optionalNumber(sampleWindow.lastOutcomeAtMs, `${field}.sampleWindow.lastOutcomeAtMs`)
  }
  return {
    samples: optionalNumber(value.samples, `${field}.samples`),
    rankIc: optionalNumber(value.rankIc, `${field}.rankIc`),
    effectiveSamples: optionalNumber(value.effectiveSamples, `${field}.effectiveSamples`),
    costAdjustedContribution:
      optionalNumber(value.costAdjustedContribution, `${field}.costAdjustedContribution`),
    costEvidence,
    sampleWindow,
    raw: { ...value },
  }
}

export function normalizeFactorTrial(value: unknown, index: number): FactorTrial {
  if (!isRecord(value)) throw new Error(`第 ${index + 1} 条试验记录格式无效。`)
  const status = requiredText(value.status, `trials[${index}].status`)
  const result = optionalRecord(value.result, `trials[${index}].result`)
  return {
    evaluationKey: requiredText(value.evaluationKey, `trials[${index}].evaluationKey`),
    hypothesisKey: requiredText(value.hypothesisKey, `trials[${index}].hypothesisKey`),
    rawMetricsKey: optionalText(value.rawMetricsKey, `trials[${index}].rawMetricsKey`),
    formulaId: requiredText(value.formulaId, `trials[${index}].formulaId`),
    formula: optionalText(value.formula, `trials[${index}].formula`),
    formulaVersion: optionalVersion(value.formulaVersion, `trials[${index}].formulaVersion`),
    instId: optionalText(value.instId, `trials[${index}].instId`),
    source: optionalText(value.source, `trials[${index}].source`),
    applicableMarket: optionalText(value.applicableMarket, `trials[${index}].applicableMarket`),
    predictionTarget: optionalText(value.predictionTarget, `trials[${index}].predictionTarget`),
    direction: optionalScalarText(value.direction, `trials[${index}].direction`),
    lookbackBars: optionalNumber(value.lookbackBars, `trials[${index}].lookbackBars`),
    costBps: optionalNumber(value.costBps, `trials[${index}].costBps`),
    status,
    category: classifyFactorTrial(status),
    score: optionalNumber(value.score, `trials[${index}].score`),
    stage: optionalText(value.stage, `trials[${index}].stage`),
    reason: optionalText(value.reason, `trials[${index}].reason`),
    pValue: optionalNumber(value.pValue, `trials[${index}].pValue`),
    adjustedPValue: optionalNumber(value.adjustedPValue, `trials[${index}].adjustedPValue`),
    costAdjustedContribution:
      optionalNumber(value.costAdjustedContribution, `trials[${index}].costAdjustedContribution`),
    invalidationCondition:
      optionalText(value.invalidationCondition, `trials[${index}].invalidationCondition`),
    duplicateOf: optionalText(value.duplicateOf, `trials[${index}].duplicateOf`),
    development: normalizeTrialSegment(value.development, `trials[${index}].development`),
    holdout: normalizeTrialSegment(value.holdout, `trials[${index}].holdout`),
    selectionPolicy: optionalRecord(value.selectionPolicy, `trials[${index}].selectionPolicy`),
    evidenceSummary: optionalRecord(value.evidenceSummary, `trials[${index}].evidenceSummary`),
    independentHoldout: optionalBoolean(
      value.independentHoldout,
      `trials[${index}].independentHoldout`,
    ),
    evidenceUse: optionalText(value.evidenceUse, `trials[${index}].evidenceUse`),
    result,
  }
}

function normalizeTaskRequest(value: unknown): FactorTaskRequest | null {
  if (value === undefined || value === null) return null
  if (!isRecord(value)) throw new Error('request 必须是对象。')
  const instIds = value.instIds
  if (!Array.isArray(instIds) || instIds.some(item => typeof item !== 'string')) {
    throw new Error('request.instIds 必须是字符串数组。')
  }
  const bars = optionalNumber(value.bars, 'request.bars')
  const horizon = optionalNumber(value.horizon, 'request.horizon')
  if (bars === null || horizon === null) throw new Error('request 缺少周期、根数或观察期。')
  return {
    instIds: instIds.map(item => item as string),
    bar: requiredText(value.bar, 'request.bar'),
    bars,
    horizon,
  }
}

function normalizeProgress(value: unknown): { completed: number; total: number } | null {
  if (value === undefined || value === null) return null
  if (!isRecord(value)) throw new Error('progress 必须是对象。')
  const completed = optionalNumber(value.completed, 'progress.completed')
  const total = optionalNumber(value.total, 'progress.total')
  if (completed === null || total === null) throw new Error('progress 缺少完成数或总数。')
  if (!Number.isInteger(completed) || !Number.isInteger(total) || completed < 0 || total < 0) {
    throw new Error('progress 必须是非负整数。')
  }
  return { completed, total }
}

export function normalizeFactorTaskSummary(value: unknown): FactorTaskSummary {
  if (!isRecord(value)) throw new Error('任务记录格式无效。')
  const status = value.status
  if (!isFactorTaskStatus(status)) throw new Error('任务状态无效。')
  const result = value.result ?? null
  const rawResult = isRecord(result) ? { ...result } : result
  const resultSummary = isRecord(value.resultSummary)
    ? { ...value.resultSummary }
    : isRecord(result) && isRecord(result.resultSummary)
      ? { ...result.resultSummary }
      : null
  return {
    id: requiredText(value.id, 'id'),
    triggerType: optionalText(value.triggerType, 'triggerType') ?? 'UNKNOWN',
    status,
    enabled: optionalBoolean(value.enabled, 'enabled') ?? true,
    requestSha256: optionalText(value.requestSha256, 'requestSha256'),
    inputSha256: optionalText(value.inputSha256, 'inputSha256'),
    planSha256: optionalText(value.planSha256, 'planSha256'),
    idempotencyKey: optionalText(value.idempotencyKey, 'idempotencyKey'),
    methodVersion: optionalVersion(value.methodVersion, 'methodVersion'),
    codeRevision: optionalVersion(value.codeRevision, 'codeRevision'),
    closedThrough: optionalNumber(value.closedThrough, 'closedThrough'),
    request: normalizeTaskRequest(value.request),
    progress: normalizeProgress(value.progress),
    createdAt: optionalText(value.createdAt, 'createdAt'),
    startedAt: optionalText(value.startedAt, 'startedAt'),
    finishedAt: optionalText(value.finishedAt, 'finishedAt'),
    failureCode: optionalText(value.failureCode, 'failureCode'),
    failureReason: optionalText(value.failureReason, 'failureReason'),
    resultSummary,
    result: rawResult,
  }
}

function normalizeSchedule(value: unknown): FactorTaskSchedule {
  if (!isRecord(value)) throw new Error('schedule 必须是对象。')
  const enabled = optionalBoolean(value.enabled, 'schedule.enabled')
  const workerEnabled = optionalBoolean(value.workerEnabled, 'schedule.workerEnabled')
  const operatorEnabled = optionalBoolean(value.operatorEnabled, 'schedule.operatorEnabled')
  const configuredEnabled = optionalBoolean(value.configuredEnabled, 'schedule.configuredEnabled')
  if (enabled === null || workerEnabled === null) throw new Error('schedule 缺少启用状态。')
  return {
    enabled,
    workerEnabled,
    ...(operatorEnabled === null ? {} : { operatorEnabled }),
    ...(configuredEnabled === null ? {} : { configuredEnabled }),
  }
}

export function normalizeFactorTaskList(value: unknown): FactorTaskList {
  if (!isRecord(value)) throw new Error('任务列表响应无效。')
  const tasks = value.tasks
  if (!Array.isArray(tasks)) throw new Error('任务列表响应缺少 tasks。')
  return {
    tasks: tasks.map(item => normalizeFactorTaskSummary(item)),
    schedule: normalizeSchedule(value.schedule),
  }
}

function normalizeEvents(value: unknown): FactorTaskEvent[] {
  if (value === undefined || value === null) return []
  if (!Array.isArray(value)) throw new Error('events 必须是数组。')
  return value.map((item, index) => {
    if (!isRecord(item)) throw new Error(`第 ${index + 1} 条事件格式无效。`)
    return {
      sequence: optionalNumber(item.sequence, `events[${index}].sequence`),
      type: optionalText(item.type, `events[${index}].type`),
      at: optionalText(item.at, `events[${index}].at`),
      message: optionalText(item.message, `events[${index}].message`),
    }
  })
}

function normalizeLeakageCheck(value: unknown): FactorLeakageCheck | null {
  if (value === undefined || value === null) return null
  if (!isRecord(value)) throw new Error('leakageCheck 必须是对象。')
  return {
    passed: optionalBoolean(value.passed, 'leakageCheck.passed'),
    reason: optionalText(value.reason, 'leakageCheck.reason'),
    checkedAt: optionalText(value.checkedAt, 'leakageCheck.checkedAt'),
  }
}

export function normalizeFactorTaskDetail(value: unknown): FactorTaskDetail {
  if (!isRecord(value)) throw new Error('任务详情响应无效。')
  const summary = normalizeFactorTaskSummary(value)
  const trials = value.trials
  if (!Array.isArray(trials)) throw new Error('任务详情缺少 trials。')
  return {
    ...summary,
    trials: trials.map((item, index) => normalizeFactorTrial(item, index)),
    events: normalizeEvents(value.events),
    leakageCheck: normalizeLeakageCheck(value.leakageCheck),
  }
}

export function summarizeFactorTrials(trials: FactorTrial[]): FactorTaskSummaryCounts {
  const counts: FactorTaskSummaryCounts = {
    total: trials.length,
    accepted: 0,
    eliminated: 0,
    failed: 0,
    timedOut: 0,
    budgetExhausted: 0,
    duplicate: 0,
    other: 0,
  }
  for (const trial of trials) {
    if (trial.category === 'ACCEPTED') counts.accepted += 1
    else if (trial.category === 'ELIMINATED') counts.eliminated += 1
    else if (trial.category === 'FAILED') counts.failed += 1
    else if (trial.category === 'TIMEOUT') counts.timedOut += 1
    else if (trial.category === 'BUDGET_EXHAUSTED') counts.budgetExhausted += 1
    else if (trial.category === 'DUPLICATE') counts.duplicate += 1
    else counts.other += 1
  }
  return counts
}

export function collectFactorCandidates(trials: FactorTrial[]): FactorCandidate[] {
  return trials
    .filter(trial => trial.category === 'ACCEPTED')
    .map(trial => ({
      id: trial.evaluationKey,
      formulaId: trial.formulaId,
      instId: trial.instId,
      costAdjustedContribution: trial.costAdjustedContribution,
      note: trial.reason,
    }))
}

export function createFactorIdempotencyKey(random: () => string = defaultRandomKey): string {
  const key = random()
  if (typeof key !== 'string' || key.trim() === '') throw new Error('幂等键为空。')
  return key.trim().slice(0, 128)
}

function defaultRandomKey(): string {
  const crypto = globalThis.crypto
  if (crypto && typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  return `f${Date.now().toString(36)}${Math.random().toString(36).slice(2, 12)}`
}

function canonicalRequest(request: FactorTaskRequest): string {
  return JSON.stringify({
    instIds: [...request.instIds].sort(),
    bar: request.bar,
    bars: request.bars,
    horizon: request.horizon,
  })
}

const initialState = (): FactorTaskPanelState => ({
  tasks: [],
  schedule: { enabled: false, workerEnabled: false },
  detail: null,
  selectedId: null,
  loadingList: false,
  loadingDetail: false,
  submitting: false,
  error: '',
  actionError: '',
  pendingSubmission: null,
})

export function createFactorTaskPanelController(
  dependencies: FactorTaskPanelDependencies,
): FactorTaskPanelController {
  const {
    transport,
    now = () => Date.now(),
    randomKey = defaultRandomKey,
    setTimeout: scheduleTimer = (callback, delay) => globalThis.setTimeout(callback, delay),
    clearTimeout: cancelTimer = handle => globalThis.clearTimeout(handle),
    pollIntervalMillis = FACTOR_TASK_POLL_INTERVAL_MILLIS,
    onStateChange,
  } = dependencies

  let state = initialState()
  let listGeneration = 0
  let detailGeneration = 0
  let active = false
  let disposed = false
  let pollTimer: ReturnType<typeof setTimeout> | undefined
  let pollActive = false
  let listController: AbortController | null = null
  let detailController: AbortController | null = null
  let writeGeneration = 0
  let submitController: AbortController | null = null
  let actionController: AbortController | null = null
  let scheduleController: AbortController | null = null
  const idempotencyKeys = new Map<string, string>()

  const publish = (patch: Partial<FactorTaskPanelState>): void => {
    state = { ...state, ...patch }
    onStateChange?.({ ...state })
  }

  const clearPoll = (): void => {
    if (pollActive && pollTimer !== undefined) cancelTimer(pollTimer)
    pollTimer = undefined
    pollActive = false
  }

  const abortReads = (): void => {
    listController?.abort()
    listController = null
    detailController?.abort()
    detailController = null
  }

  const abortWrites = (): void => {
    submitController?.abort()
    submitController = null
    actionController?.abort()
    actionController = null
    scheduleController?.abort()
    scheduleController = null
  }

  const currentWrite = (generation: number): boolean => !disposed && generation === writeGeneration

  const schedulePoll = (): void => {
    clearPoll()
    if (!active || disposed || state.detail === null) return
    if (isTerminalFactorTask(state.detail)) return
    pollTimer = scheduleTimer(() => {
      pollActive = false
      pollTimer = undefined
      if (!active || disposed) return
      void loadDetail(state.selectedId, true)
    }, pollIntervalMillis)
    pollActive = true
  }

  const request = async (
    method: 'GET' | 'POST',
    path: string,
    body: unknown,
    options: { signal?: AbortSignal; timeout?: number; headers?: Record<string, string> } = {},
  ): Promise<FactorTaskTransportResponse> => transport.request(method, path, body, options)

  const loadList = async (): Promise<void> => {
    if (disposed) return
    const current = ++listGeneration
    listController?.abort()
    const controller = new AbortController()
    listController = controller
    publish({ loadingList: true, error: '' })
    try {
      const response = await request('GET', FACTOR_SCAN_JOBS_PATH, undefined, {
        signal: controller.signal,
        timeout: FACTOR_TASK_READ_TIMEOUT_MILLIS,
      })
      if (current !== listGeneration || disposed) return
      const list = normalizeFactorTaskList(response.data)
      publish({ tasks: list.tasks, schedule: list.schedule, loadingList: false })
    } catch (failure) {
      if (current !== listGeneration || disposed) return
      publish({ loadingList: false, error: readErrorMessage(failure) })
    } finally {
      if (listController === controller) listController = null
    }
  }

  const loadDetail = async (id: string | null, polling = false): Promise<void> => {
    if (disposed) return
    if (!id) {
      ++detailGeneration
      detailController?.abort()
      detailController = null
      publish({ detail: null, selectedId: null })
      clearPoll()
      return
    }
    const current = ++detailGeneration
    detailController?.abort()
    const controller = new AbortController()
    detailController = controller
    publish({ selectedId: id, loadingDetail: !polling, error: '' })
    try {
      const response = await request('GET', `${FACTOR_SCAN_JOBS_PATH}/${encodeURIComponent(id)}`, undefined, {
        signal: controller.signal,
        timeout: FACTOR_TASK_READ_TIMEOUT_MILLIS,
      })
      if (current !== detailGeneration || disposed) return
      const detail = normalizeFactorTaskDetail(response.data)
      publish({ detail, loadingDetail: false })
      schedulePoll()
    } catch (failure) {
      if (current !== detailGeneration || disposed) return
      publish({ loadingDetail: false, error: readErrorMessage(failure) })
    } finally {
      if (detailController === controller) detailController = null
    }
  }

  const submit = async (requestBody: FactorTaskRequest): Promise<FactorTaskSubmissionResult> => {
    if (disposed) return { accepted: false, taskId: null, pending: false }
    const generation = writeGeneration
    const canonical = canonicalRequest(requestBody)
    const key = idempotencyKeys.get(canonical) ?? createFactorIdempotencyKey(randomKey)
    idempotencyKeys.set(canonical, key)
    submitController?.abort()
    const controller = new AbortController()
    submitController = controller
    publish({ submitting: true, error: '', actionError: '' })
    try {
      const response = await request('POST', FACTOR_SCAN_JOBS_PATH, requestBody, {
        signal: controller.signal,
        timeout: FACTOR_TASK_SUBMIT_TIMEOUT_MILLIS,
        headers: { 'Idempotency-Key': key },
      })
      if (!currentWrite(generation)) return { accepted: false, taskId: null, pending: false }
      if (response.status !== 202 && response.status !== 200 && response.status !== 201) {
        publish({ submitting: false, error: '任务提交未被接受，请稍后重试。' })
        return { accepted: false, taskId: null, pending: false }
      }
      const taskId = readTaskId(response.data)
      if (taskId === null) {
        publish({ submitting: false, error: '任务提交响应缺少任务编号。' })
        return { accepted: false, taskId: null, pending: false }
      }
      publish({
        submitting: false,
        pendingSubmission: null,
        selectedId: taskId,
      })
      await loadList()
      await loadDetail(taskId)
      return currentWrite(generation)
        ? { accepted: true, taskId, pending: false }
        : { accepted: false, taskId: null, pending: false }
    } catch (failure) {
      if (!currentWrite(generation)) return { accepted: false, taskId: null, pending: false }
      // A timed out submission may already have reached the server. Keep the
      // idempotency key so the operator can look the task up instead of
      // replaying the write.
      const status = transportStatus(failure)
      if (status !== null && status >= 400 && status < 500 && ![408, 409, 425].includes(status)) {
        publish({ submitting: false, error: readErrorMessage(failure) })
        return { accepted: false, taskId: null, pending: false }
      }
      publish({
        submitting: false,
        pendingSubmission: { idempotencyKey: key, request: requestBody, createdAt: now() },
        error: '提交结果未知，未自动重发。请在任务列表按幂等键或任务编号查询状态。',
      })
      return { accepted: false, taskId: null, pending: true }
    } finally {
      if (submitController === controller) submitController = null
    }
  }

  const runAction = async (id: string, action: 'cancel' | 'disable' | 'enable'): Promise<boolean> => {
    if (disposed) return false
    const generation = writeGeneration
    actionController?.abort()
    const controller = new AbortController()
    actionController = controller
    publish({ actionError: '' })
    try {
      const response = await request('POST', `${FACTOR_SCAN_JOBS_PATH}/${encodeURIComponent(id)}/${action}`, {}, {
        signal: controller.signal,
        timeout: FACTOR_TASK_SUBMIT_TIMEOUT_MILLIS,
      })
      if (!currentWrite(generation)) return false
      if (response.status < 200 || response.status >= 300) {
        publish({ actionError: '任务操作未被接受。' })
        return false
      }
      await loadList()
      if (state.selectedId === id) await loadDetail(id, true)
      return currentWrite(generation)
    } catch (failure) {
      if (!currentWrite(generation)) return false
      publish({ actionError: '任务操作未完成，请刷新列表确认当前状态。' })
      return false
    } finally {
      if (actionController === controller) actionController = null
    }
  }

  const cancel = (id: string): Promise<boolean> => runAction(id, 'cancel')
  const disable = (id: string): Promise<boolean> => runAction(id, 'disable')
  const enable = (id: string): Promise<boolean> => runAction(id, 'enable')

  const setSchedule = async (enabled: boolean): Promise<boolean> => {
    if (disposed) return false
    const generation = writeGeneration
    scheduleController?.abort()
    const controller = new AbortController()
    scheduleController = controller
    publish({ actionError: '' })
    try {
      const response = await request('POST', FACTOR_SCAN_SCHEDULE_PATH, { enabled }, {
        signal: controller.signal,
        timeout: FACTOR_TASK_SUBMIT_TIMEOUT_MILLIS,
      })
      if (!currentWrite(generation)) return false
      if (response.status < 200 || response.status >= 300) {
        publish({ actionError: '调度开关未被接受，已保留原状态。' })
        return false
      }
      await loadList()
      return currentWrite(generation)
    } catch (failure) {
      if (!currentWrite(generation)) return false
      publish({ actionError: '调度开关未变更，已保留原状态。' })
      return false
    } finally {
      if (scheduleController === controller) scheduleController = null
    }
  }

  const resolvePending = (): FactorTaskSummary | null => {
    const pending = state.pendingSubmission
    if (!pending) return null
    return state.tasks.find(task => task.idempotencyKey === pending.idempotencyKey) ?? null
  }

  const setActive = (next: boolean): void => {
    active = next
    if (!next) {
      clearPoll()
      abortReads()
      ++listGeneration
      ++detailGeneration
      publish({ loadingList: false, loadingDetail: false })
      return
    }
    if (state.selectedId) schedulePoll()
  }

  const reset = (): void => {
    ++writeGeneration
    abortWrites()
    ++listGeneration
    ++detailGeneration
    clearPoll()
    abortReads()
    idempotencyKeys.clear()
    state = initialState()
    onStateChange?.({ ...state })
  }

  const dispose = (): void => {
    disposed = true
    ++writeGeneration
    abortWrites()
    ++listGeneration
    ++detailGeneration
    clearPoll()
    abortReads()
    idempotencyKeys.clear()
    state = initialState()
    onStateChange?.({ ...state })
  }

  return {
    getState: () => ({ ...state }),
    setActive,
    loadList,
    loadDetail,
    submit,
    cancel,
    disable,
    enable,
    setSchedule,
    resolvePending,
    reset,
    dispose,
  }
}

function readTaskId(value: unknown): string | null {
  if (!isRecord(value)) return null
  const taskId = value.taskId ?? value.id ?? value.jobId
  if (typeof taskId !== 'string' || taskId.trim() === '') return null
  return taskId.trim()
}

function readErrorMessage(failure: unknown): string {
  if (failure && typeof failure === 'object') {
    const response = (failure as { response?: { data?: { detail?: unknown } } }).response
    const detail = response?.data?.detail
    if (typeof detail === 'string' && detail.trim() !== '') return detail
  }
  return '因子挖掘任务暂未更新，请重试。'
}

function transportStatus(failure: unknown): number | null {
  if (!failure || typeof failure !== 'object') return null
  const status = (failure as { response?: { status?: unknown } }).response?.status
  return typeof status === 'number' && Number.isInteger(status) ? status : null
}
