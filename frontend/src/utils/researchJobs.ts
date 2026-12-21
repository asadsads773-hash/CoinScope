import type {
  ResearchJob,
  ResearchJobCancelResult,
  ResearchJobDataRange,
  ResearchJobError,
  ResearchJobList,
  ResearchJobServiceStatus,
  ResearchMarketSchedule,
  ResearchMarketSetting,
  ResearchMarketSettings,
  ResearchScheduleBucket,
  ResearchJobStatus,
  ResearchJobStatusResponse,
  ResearchJobSubmitResult,
  ResearchScheduleStatus,
  ResearchSubscriptionStatus,
} from '../types/researchJobs.ts'

export const RESEARCH_JOB_TYPE = 'MARKET_STATE_4H'
export const RESEARCH_LEGACY_JOB_TYPE = 'BTC_MARKET_STATE_4H'
export const RESEARCH_INST_ID = 'BTC-USDT-SWAP'
export const RESEARCH_BAR = '4H'
export const RESEARCH_MARKETS = [
  { instId: 'BTC-USDT-SWAP', code: 'BTC', label: 'BTC · 比特币永续' },
  { instId: 'XAU-USDT-SWAP', code: 'XAU', label: 'XAU · 黄金永续' },
  { instId: 'QQQ-USDT-SWAP', code: 'QQQ', label: 'QQQ · 纳指永续' },
  { instId: 'SPY-USDT-SWAP', code: 'SPY', label: 'SPY · 标普500永续' },
] as const
export const RESEARCH_MARKET_INST_IDS = RESEARCH_MARKETS.map(item => item.instId)
export const researchMarketLabel = (instId: string): string => (
  RESEARCH_MARKETS.find(item => item.instId === instId)?.label ?? instId
)

const JOB_STATUSES: readonly ResearchJobStatus[] = [
  'QUEUED',
  'CLAIMED',
  'RUNNING',
  'RETRYING',
  'CANCEL_REQUESTED',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'CANCELED',
]

const TERMINAL_STATUSES = new Set<ResearchJobStatus>([
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'CANCELED',
])

const SUBSCRIPTION_STATUSES: readonly ResearchSubscriptionStatus[] = [
  'connecting',
  'streaming',
  'retrying',
  'polling',
  'stopped',
  'failed',
]

const JOB_STATUS_LABELS: Record<ResearchJobStatus, string> = {
  QUEUED: '排队中',
  CLAIMED: '已领取',
  RUNNING: '运行中',
  RETRYING: '重试中',
  CANCEL_REQUESTED: '已请求取消',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
  CANCELED: '已取消',
}

const SUBSCRIPTION_LABELS: Record<ResearchSubscriptionStatus, string> = {
  connecting: '连接中',
  streaming: '实时推送',
  retrying: '重连中',
  polling: '只读轮询',
  stopped: '已停止',
  failed: '连接失败',
}

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)

const isFiniteNumber = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)

const isInteger = (value: unknown): value is number => (
  isFiniteNumber(value) && Number.isInteger(value)
)

const invalid = (message: string): never => {
  throw new Error(message)
}

const requiredText = (value: unknown, field: string): string => (
  typeof value === 'string' && value.trim() !== '' ? value : invalid(`研究任务响应缺少 ${field}`)
)

const optionalText = (value: unknown, field: string): string | null => {
  if (value === null || value === undefined) return null
  return typeof value === 'string' ? value : invalid(`研究任务响应字段 ${field} 无效`)
}

const optionalInstant = (value: unknown, field: string): string | null => {
  const text = optionalText(value, field)
  if (text === null || text === '') return null
  return Number.isFinite(Date.parse(text)) ? text : invalid(`研究任务响应时间 ${field} 无效`)
}

const requiredInstant = (value: unknown, field: string): string => {
  const text = requiredText(value, field)
  return Number.isFinite(Date.parse(text)) ? text : invalid(`研究任务响应时间 ${field} 无效`)
}

export const isResearchJobStatus = (value: unknown): value is ResearchJobStatus => (
  typeof value === 'string' && (JOB_STATUSES as readonly string[]).includes(value)
)

export const isTerminalResearchJobStatus = (status: string): boolean => (
  TERMINAL_STATUSES.has(status.toUpperCase() as ResearchJobStatus)
)

export const isResearchSubscriptionStatus = (value: unknown): value is ResearchSubscriptionStatus => (
  typeof value === 'string' && (SUBSCRIPTION_STATUSES as readonly string[]).includes(value)
)

export const researchJobStatusLabel = (status: string): string => (
  isResearchJobStatus(status) ? JOB_STATUS_LABELS[status] : status || '未知'
)

export const researchJobStatusTone = (status: string): string => {
  if (status === 'SUCCEEDED') return 'positive'
  if (status === 'FAILED') return 'negative'
  if (status === 'RUNNING' || status === 'CLAIMED' || status === 'CANCEL_REQUESTED') return 'active'
  return ''
}

export const researchSubscriptionLabel = (status: string): string => (
  isResearchSubscriptionStatus(status) ? SUBSCRIPTION_LABELS[status] : '未知'
)

function normalizeDataRange(value: unknown): ResearchJobDataRange | null {
  if (value === null || value === undefined) return null
  if (!isRecord(value)) return invalid('研究任务数据范围无效')
  return {
    start: requiredInstant(value.start, 'dataRange.start'),
    end: requiredInstant(value.end, 'dataRange.end'),
  }
}

function normalizeError(value: unknown): ResearchJobError | null {
  if (value === null || value === undefined) return null
  if (!isRecord(value)) return invalid('研究任务失败原因无效')
  return {
    code: typeof value.code === 'string' && value.code.trim() !== '' ? value.code : invalid('研究任务失败原因缺少 code'),
    message: typeof value.message === 'string' && value.message.trim() !== '' ? value.message : invalid('研究任务失败原因缺少 message'),
    at: optionalInstant(value.at, 'error.at'),
  }
}

export function normalizeResearchJob(value: unknown): ResearchJob {
  if (!isRecord(value)) return invalid('研究任务响应无效')
  const progress = value.progress
  if (!isFiniteNumber(progress) || progress < 0 || progress > 100) return invalid('研究任务进度无效')
  const attempt = value.attempt
  if (!isInteger(attempt) || attempt < 0) return invalid('研究任务尝试次数无效')
  const maxAttempts = value.maxAttempts
  if (!isInteger(maxAttempts) || maxAttempts < 1) return invalid('研究任务最大尝试次数无效')
  if (typeof value.cancelRequested !== 'boolean') return invalid('研究任务取消标记无效')
  const job: ResearchJob = {
    jobId: requiredText(value.jobId, 'jobId'),
    jobType: requiredText(value.jobType, 'jobType'),
    instId: requiredText(value.instId, 'instId'),
    bar: requiredText(value.bar, 'bar'),
    status: isResearchJobStatus(value.status) ? value.status : invalid('研究任务状态无效'),
    progress,
    attempt,
    maxAttempts,
    idempotencyKey: requiredText(value.idempotencyKey, 'idempotencyKey'),
    inputDigest: requiredText(value.inputDigest, 'inputDigest'),
    algorithmVersion: requiredText(value.algorithmVersion, 'algorithmVersion'),
    createdAt: requiredInstant(value.createdAt, 'createdAt'),
    startedAt: optionalInstant(value.startedAt, 'startedAt'),
    finishedAt: optionalInstant(value.finishedAt, 'finishedAt'),
    cancelRequested: value.cancelRequested,
    dataRange: normalizeDataRange(value.dataRange),
    result: value.result === undefined ? null : value.result,
    error: normalizeError(value.error),
  }
  if (value.market !== undefined && value.market !== null) job.market = requiredText(value.market, 'market')
  if (value.marketCode !== undefined && value.marketCode !== null) job.marketCode = requiredText(value.marketCode, 'marketCode')
  if (value.timeframe !== undefined && value.timeframe !== null) job.timeframe = requiredText(value.timeframe, 'timeframe')
  if (value.closeAt !== undefined) {
    const closeAt = optionalInstant(value.closeAt, 'closeAt')
    job.closeAt = closeAt
  }
  if (value.triggerKind !== undefined) job.triggerKind = optionalText(value.triggerKind, 'triggerKind')
  if (typeof value.terminal === 'boolean') job.terminal = value.terminal
  if (value.parameters !== undefined) {
    job.parameters = isRecord(value.parameters) ? { ...value.parameters } : null
  }
  return job
}

export function normalizeResearchJobList(value: unknown): ResearchJobList {
  if (!isRecord(value) || !Array.isArray(value.jobs)) return invalid('研究任务列表响应无效')
  const count = value.count
  if (!isInteger(count) || count < 0) return invalid('研究任务列表计数无效')
  return {
    jobs: value.jobs.map(normalizeResearchJob),
    count,
    idempotencyKey: optionalText(value.idempotencyKey, 'idempotencyKey'),
  }
}

export function normalizeResearchJobSubmitResponse(value: unknown): ResearchJobSubmitResult {
  if (!isRecord(value)) return invalid('研究任务提交响应无效')
  return {
    jobId: requiredText(value.jobId, 'jobId'),
    status: isResearchJobStatus(value.status) ? value.status : invalid('研究任务状态无效'),
    jobType: requiredText(value.jobType, 'jobType'),
    instId: requiredText(value.instId, 'instId'),
    bar: requiredText(value.bar, 'bar'),
    idempotencyKey: requiredText(value.idempotencyKey, 'idempotencyKey'),
    inputDigest: requiredText(value.inputDigest, 'inputDigest'),
    algorithmVersion: requiredText(value.algorithmVersion, 'algorithmVersion'),
    createdAt: requiredInstant(value.createdAt, 'createdAt'),
    reused: value.reused === true,
    recovered: value.recovered === true,
  }
}

export function normalizeResearchJobCancelResponse(value: unknown): ResearchJobCancelResult {
  if (!isRecord(value)) return invalid('研究任务取消响应无效')
  return {
    jobId: requiredText(value.jobId, 'jobId'),
    accepted: value.accepted === true,
    status: isResearchJobStatus(value.status) ? value.status : invalid('研究任务状态无效'),
    cancelRequested: value.cancelRequested === true,
    at: optionalInstant(value.at, 'at'),
  }
}

function normalizeNullableCount(value: unknown, field: string): number | null {
  if (value === null || value === undefined) return null
  if (!isFiniteNumber(value) || value < 0) return invalid(`研究服务字段 ${field} 无效`)
  return value
}

function optionalBoolean(value: unknown, field: string): boolean | null {
  if (value === null || value === undefined) return null
  if (typeof value !== 'boolean') return invalid(`研究服务字段 ${field} 无效`)
  return value
}

function optionalCount(value: unknown, field: string): number | null {
  if (value === null || value === undefined) return null
  if (!isInteger(value) || value < 0) return invalid(`研究任务字段 ${field} 无效`)
  return value
}

function normalizeServiceStatus(value: unknown): ResearchJobServiceStatus {
  if (!isRecord(value)) return invalid('研究服务状态无效')
  if (typeof value.available !== 'boolean') return invalid('研究服务状态缺少可用标记')
  const queueLength = normalizeNullableCount(value.queueLength, 'queueLength')
  const oldestWaitingSeconds = normalizeNullableCount(value.oldestWaitingSeconds, 'oldestWaitingSeconds')
  const workerHeartbeatAgeSeconds = normalizeNullableCount(value.workerHeartbeatAgeSeconds, 'workerHeartbeatAgeSeconds')
  const workerHealthy = value.workerHealthy === undefined ? null : value.workerHealthy
  if (workerHealthy !== null && typeof workerHealthy !== 'boolean') return invalid('研究服务 Worker 心跳状态无效')
  if (value.available) {
    if (queueLength === null || oldestWaitingSeconds === null || typeof workerHealthy !== 'boolean') {
      return invalid('研究服务可用时缺少队列或 Worker 状态')
    }
  }
  return {
    available: value.available,
    service: optionalText(value.service, 'service'),
    version: optionalText(value.version, 'version'),
    queueLength,
    oldestWaitingSeconds,
    workerHeartbeatAt: optionalInstant(value.workerHeartbeatAt, 'workerHeartbeatAt'),
    workerHeartbeatAgeSeconds,
    workerHealthy,
    intakeEnabled: optionalBoolean(value.intakeEnabled, 'intakeEnabled'),
    claimEnabled: optionalBoolean(value.claimEnabled, 'claimEnabled'),
    claimState: optionalText(value.claimState, 'claimState'),
    queueState: optionalText(value.queueState, 'queueState'),
    executableQueueLength: normalizeNullableCount(value.executableQueueLength, 'executableQueueLength'),
    workerHeartbeatState: optionalText(value.workerHeartbeatState, 'workerHeartbeatState'),
    workerHeartbeatValid: optionalBoolean(value.workerHeartbeatValid, 'workerHeartbeatValid'),
    workerClockSkew: optionalBoolean(value.workerClockSkew, 'workerClockSkew'),
    lastSuccessAt: optionalInstant(value.lastSuccessAt, 'lastSuccessAt'),
    error: optionalText(value.error, 'error'),
  }
}

function normalizeScheduleBuckets(value: unknown, field: string): ResearchScheduleBucket[] {
  if (value === undefined || value === null) return []
  if (!Array.isArray(value)) return invalid(`研究任务字段 ${field} 无效`)
  return value.map(item => {
    if (!isRecord(item)) return invalid(`研究任务字段 ${field} 项无效`)
    const attempts = item.attempts
    if (!isInteger(attempts) || attempts < 0) return invalid(`研究任务字段 ${field}.attempts 无效`)
    return {
      instId: requiredText(item.instId, `${field}.instId`),
      bar: requiredText(item.bar, `${field}.bar`),
      status: requiredText(item.status, `${field}.status`),
      attempts,
      closedAt: requiredInstant(item.closedAt, `${field}.closedAt`),
      lastAttemptAt: optionalInstant(item.lastAttemptAt, `${field}.lastAttemptAt`),
      updatedAt: requiredInstant(item.updatedAt, `${field}.updatedAt`),
      reason: optionalText(item.reason, `${field}.reason`),
      jobId: optionalText(item.jobId, `${field}.jobId`),
    }
  })
}

function normalizeSchedule(value: unknown): ResearchScheduleStatus {
  if (!isRecord(value)) return invalid('研究任务调度状态无效')
  const schedule: ResearchScheduleStatus = {
    instId: requiredText(value.instId, 'schedule.instId'),
    bar: requiredText(value.bar, 'schedule.bar'),
    lastClosedAt: optionalInstant(value.lastClosedAt, 'schedule.lastClosedAt'),
    lastAttemptAt: optionalInstant(value.lastAttemptAt, 'schedule.lastAttemptAt'),
    lastSuccessAt: optionalInstant(value.lastSuccessAt, 'schedule.lastSuccessAt'),
    lastJobId: optionalText(value.lastJobId, 'schedule.lastJobId'),
    lastError: optionalText(value.lastError, 'schedule.lastError'),
  }
  if (value.lastSkipAt !== undefined) schedule.lastSkipAt = optionalInstant(value.lastSkipAt, 'schedule.lastSkipAt')
  if (value.lastSkipReason !== undefined) schedule.lastSkipReason = optionalText(value.lastSkipReason, 'schedule.lastSkipReason')
  schedule.pendingCount = optionalCount(value.pendingCount, 'schedule.pendingCount')
  schedule.skippedCount = optionalCount(value.skippedCount, 'schedule.skippedCount')
  schedule.closingGapCount = optionalCount(value.closingGapCount, 'schedule.closingGapCount')
  schedule.lastGapAt = optionalInstant(value.lastGapAt, 'schedule.lastGapAt')
  schedule.lastScannedCloseAt = optionalInstant(value.lastScannedCloseAt, 'schedule.lastScannedCloseAt')
  const maxCatchUpBuckets = optionalCount(value.maxCatchUpBuckets, 'schedule.maxCatchUpBuckets')
  if (maxCatchUpBuckets !== null) schedule.maxCatchUpBuckets = maxCatchUpBuckets
  schedule.pendingBuckets = normalizeScheduleBuckets(value.pendingBuckets, 'schedule.pendingBuckets')
  schedule.skippedBuckets = normalizeScheduleBuckets(value.skippedBuckets, 'schedule.skippedBuckets')
  if (value.markets !== undefined) {
    if (!Array.isArray(value.markets)) return invalid('研究任务调度市场列表无效')
    schedule.markets = value.markets.map(normalizeMarketSchedule)
  }
  return schedule
}

function normalizeMarketSchedule(value: unknown): ResearchMarketSchedule {
  if (!isRecord(value)) return invalid('市场调度状态无效')
  if (typeof value.enabled !== 'boolean') return invalid('市场调度启用状态无效')
  return {
    instId: requiredText(value.instId, 'schedule.market.instId'),
    code: requiredText(value.code, 'schedule.market.code'),
    bar: requiredText(value.bar, 'schedule.market.bar'),
    enabled: value.enabled,
    lastClosedAt: optionalInstant(value.lastClosedAt, 'schedule.market.lastClosedAt'),
    lastAttemptAt: optionalInstant(value.lastAttemptAt, 'schedule.market.lastAttemptAt'),
    lastSuccessAt: optionalInstant(value.lastSuccessAt, 'schedule.market.lastSuccessAt'),
    lastSkipAt: optionalInstant(value.lastSkipAt, 'schedule.market.lastSkipAt'),
    lastJobId: optionalText(value.lastJobId, 'schedule.market.lastJobId'),
    lastError: optionalText(value.lastError, 'schedule.market.lastError'),
    lastSkipReason: optionalText(value.lastSkipReason, 'schedule.market.lastSkipReason'),
    pendingCount: optionalCount(value.pendingCount, 'schedule.market.pendingCount'),
    skippedCount: optionalCount(value.skippedCount, 'schedule.market.skippedCount'),
    closingGapCount: optionalCount(value.closingGapCount, 'schedule.market.closingGapCount'),
    lastGapAt: optionalInstant(value.lastGapAt, 'schedule.market.lastGapAt'),
    lastScannedCloseAt: optionalInstant(value.lastScannedCloseAt, 'schedule.market.lastScannedCloseAt'),
    pendingBuckets: normalizeScheduleBuckets(value.pendingBuckets, 'schedule.market.pendingBuckets'),
    skippedBuckets: normalizeScheduleBuckets(value.skippedBuckets, 'schedule.market.skippedBuckets'),
  }
}

function normalizeMarketSetting(value: unknown): ResearchMarketSetting {
  if (!isRecord(value)) return invalid('市场设置项无效')
  if (typeof value.enabled !== 'boolean') return invalid('市场启用状态无效')
  return {
    instId: requiredText(value.instId, 'settings.market.instId'),
    code: requiredText(value.code, 'settings.market.code'),
    enabled: value.enabled,
    updatedBy: optionalText(value.updatedBy, 'settings.market.updatedBy'),
    updatedAt: optionalInstant(value.updatedAt, 'settings.market.updatedAt'),
  }
}

export function normalizeResearchMarketSettings(value: unknown): ResearchMarketSettings {
  if (!isRecord(value) || !Array.isArray(value.markets)) return invalid('市场状态任务设置无效')
  const markets = value.markets.map(normalizeMarketSetting)
  const ids = markets.map(item => item.instId)
  if (new Set(ids).size !== ids.length || ids.length !== RESEARCH_MARKETS.length
    || RESEARCH_MARKETS.some(item => !ids.includes(item.instId))) {
    return invalid('市场状态任务设置必须完整覆盖 BTC、XAU、QQQ、SPY')
  }
  return {
    taskType: requiredText(value.taskType, 'settings.taskType'),
    algorithmVersion: requiredText(value.algorithmVersion, 'settings.algorithmVersion'),
    bar: requiredText(value.bar, 'settings.bar'),
    markets,
    checkedAt: requiredInstant(value.checkedAt, 'settings.checkedAt'),
  }
}

export function normalizeResearchJobStatusResponse(value: unknown): ResearchJobStatusResponse {
  if (!isRecord(value)) return invalid('研究服务状态响应无效')
  if (typeof value.enabled !== 'boolean' || typeof value.jobsEnabled !== 'boolean'
    || typeof value.scheduleEnabled !== 'boolean' || typeof value.configured !== 'boolean') {
    return invalid('研究服务开关状态无效')
  }
  const response: ResearchJobStatusResponse = {
    enabled: value.enabled,
    jobsEnabled: value.jobsEnabled,
    scheduleEnabled: value.scheduleEnabled,
    configured: value.configured,
    service: normalizeServiceStatus(value.service),
    schedule: normalizeSchedule(value.schedule),
    ...(value.settings === undefined ? {} : { settings: normalizeResearchMarketSettings(value.settings) }),
    checkedAt: requiredInstant(value.checkedAt, 'checkedAt'),
  }
  const heartbeat = response.service.workerHeartbeatAt
  if (heartbeat !== null) {
    const heartbeatMs = Date.parse(heartbeat)
    const checkedMs = Date.parse(response.checkedAt)
    if (Number.isFinite(heartbeatMs) && Number.isFinite(checkedMs) && heartbeatMs > checkedMs + 5_000) {
      response.service.workerClockSkew = true
      response.service.workerHeartbeatValid = false
      response.service.workerHealthy = false
      response.service.workerHeartbeatAgeSeconds = null
    }
  }
  if (response.service.claimEnabled === false) response.service.workerHealthy = false
  return response
}

export function isResearchJobStatusResponse(value: unknown): boolean {
  try {
    normalizeResearchJobStatusResponse(value)
    return true
  } catch {
    return false
  }
}
