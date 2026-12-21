import type {
  AuthSnapshot,
  ResearchJobEvent,
  ResearchJobSnapshot,
  ResearchSubscriptionOptions,
  SubscriptionState,
} from '../types/transport.ts'
import type {
  ResearchJob,
  ResearchJobsPanelState,
  ResearchJobSubscriptionView,
  ResearchPendingSubmission,
} from '../types/researchJobs.ts'
import { createResearchSubscriptionHub } from './researchSubscription.ts'
import {
  RESEARCH_BAR,
  RESEARCH_INST_ID,
  RESEARCH_JOB_TYPE,
  isResearchJobStatus,
  isTerminalResearchJobStatus,
  normalizeResearchJob,
  normalizeResearchJobCancelResponse,
  normalizeResearchJobList,
  normalizeResearchJobSubmitResponse,
} from './researchJobs.ts'

export const RESEARCH_JOBS_PATH = '/quant/research/jobs'
export const RESEARCH_JOB_STATUS_PATH = '/quant/research/status'
export const RESEARCH_JOBS_TIMEOUT_MILLIS = 12000
const STORAGE_PREFIX = 'coinscope:research-jobs:v1:'

export interface ResearchJobsRequestOptions {
  headers?: Record<string, string>
  timeout?: number
}

export interface ResearchJobsHttpResponse {
  status: number
  data: unknown
}

export type ResearchJobsRequest = (
  method: 'GET' | 'POST',
  path: string,
  body?: unknown,
  options?: ResearchJobsRequestOptions,
) => Promise<ResearchJobsHttpResponse>

export interface ResearchJobsStorage {
  getItem(key: string): string | null
  setItem(key: string, value: string): void
  removeItem(key: string): void
}

export interface ResearchJobsScope {
  username: string
  accountId: string
}

export interface ResearchJobsControllerDependencies {
  request: ResearchJobsRequest
  scope: () => ResearchJobsScope | null
  getSession?: () => AuthSnapshot
  subscribe?: (options: ResearchSubscriptionOptions) => () => void
  storage?: ResearchJobsStorage
  randomKey?: () => string
  onStateChange?: (state: ResearchJobsPanelState) => void
  timeoutMillis?: number
}

export interface ResearchJobListFilters {
  market?: string
  from?: string
  to?: string
}

export interface ResearchJobSubmitOptions {
  jobType?: string
  instId?: string
  bar?: string
}

export interface ResearchJobsController {
  initialize(): Promise<void>
  syncScope(): boolean
  refreshList(filters?: ResearchJobListFilters): Promise<void>
  select(jobId: string): Promise<boolean>
  submit(options?: ResearchJobSubmitOptions): Promise<void>
  recoverByKey(key: string): Promise<boolean>
  cancel(): Promise<void>
  dispose(): void
  getState(): ResearchJobsPanelState
}

interface PersistedState {
  lastJobId?: string
  pendingKey?: string
  pendingSubmissions?: ResearchPendingSubmission[]
}

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)

const emptySubscription = (): ResearchJobSubscriptionView => ({
  status: 'stopped',
  attempt: 0,
  lastError: null,
})

const initialState = (): ResearchJobsPanelState => ({
  jobs: [],
  selected: null,
  subscription: emptySubscription(),
  pendingKey: '',
  pendingSubmissions: [],
  error: '',
  notice: '',
  loading: false,
  submitting: false,
  cancelling: false,
})

function errorDetail(data: unknown, fallback: string): string {
  if (isRecord(data)) {
    if (typeof data.detail === 'string' && data.detail.trim() !== '') return data.detail
    if (typeof data.message === 'string' && data.message.trim() !== '') return data.message
  }
  return fallback
}

function messageOf(error: unknown): string {
  return error instanceof Error && error.message ? error.message : String(error)
}

function defaultRandomKey(): string {
  const cryptoApi = globalThis.crypto
  if (cryptoApi && typeof cryptoApi.randomUUID === 'function') {
    return `web-${cryptoApi.randomUUID()}`
  }
  return `web-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 14)}`
}

function defaultStorage(): ResearchJobsStorage | undefined {
  try {
    return typeof localStorage === 'undefined' ? undefined : localStorage
  } catch {
    return undefined
  }
}

function pendingSubmission(value: unknown): ResearchPendingSubmission | null {
  if (!isRecord(value) || typeof value.key !== 'string' || value.key.trim() === '') return null
  if (typeof value.jobType !== 'string' || typeof value.instId !== 'string' || typeof value.bar !== 'string') return null
  return {
    key: value.key.trim(),
    jobType: value.jobType,
    instId: value.instId,
    bar: value.bar,
    parameters: isRecord(value.parameters) ? { ...value.parameters } : {},
    requestedAt: typeof value.requestedAt === 'string' && value.requestedAt !== ''
      ? value.requestedAt : new Date(0).toISOString(),
    ...(value.legacy === true ? { legacy: true } : {}),
  }
}

function canonicalJobType(value: string): string {
  return value.trim().toUpperCase() === 'BTC_MARKET_STATE_4H' ? RESEARCH_JOB_TYPE : value.trim().toUpperCase()
}

function sameParameters(left: Record<string, unknown>, right: unknown): boolean {
  if (!isRecord(right)) return false
  const leftKeys = Object.keys(left).sort()
  const rightKeys = Object.keys(right).sort()
  return leftKeys.length === rightKeys.length
    && leftKeys.every((key, index) => key === rightKeys[index] && left[key] === right[key])
}

function sameSubmissionContext(job: ResearchJob, pending: ResearchPendingSubmission): boolean {
  return canonicalJobType(job.jobType) === canonicalJobType(pending.jobType)
    && job.instId === pending.instId
    && job.bar === pending.bar
    && sameParameters(pending.parameters, job.parameters)
}

function samePendingContext(left: ResearchPendingSubmission, right: ResearchPendingSubmission): boolean {
  return left.legacy !== true && right.legacy !== true
    && canonicalJobType(left.jobType) === canonicalJobType(right.jobType)
    && left.instId === right.instId
    && left.bar === right.bar
    && sameParameters(left.parameters, right.parameters)
}

function upsertJob(jobs: ResearchJob[], job: ResearchJob): ResearchJob[] {
  const index = jobs.findIndex(item => item.jobId === job.jobId)
  if (index < 0) return [job, ...jobs].slice(0, 50)
  const next = jobs.slice()
  next[index] = job
  return next
}

export function createResearchJobsController(
  dependencies: ResearchJobsControllerDependencies,
): ResearchJobsController {
  const {
    request,
    scope,
    subscribe: injectedSubscribe,
    storage = defaultStorage(),
    randomKey = defaultRandomKey,
    onStateChange,
    timeoutMillis = RESEARCH_JOBS_TIMEOUT_MILLIS,
  } = dependencies
  const getSession = dependencies.getSession ?? (() => {
    const current = scope()
    return {
      user: current
        ? { accountId: current.accountId, username: current.username, canTrade: true, readOnly: false }
        : null,
    }
  })

  let state = initialState()
  let activeScope: string | null = null
  let generation = 0
  let listSequence = 0
  let detailSequence = 0
  let hub: ReturnType<typeof createResearchSubscriptionHub> | null = null
  let unsubscribe: (() => void) | null = null
  const terminalRefreshed = new Set<string>()
  const terminalRefreshAttempts = new Map<string, number>()
  const terminalRefreshTimers = new Set<ReturnType<typeof setTimeout>>()
  const terminalRefreshInFlight = new Set<string>()

  const publish = (patch: Partial<ResearchJobsPanelState>): void => {
    state = { ...state, ...patch }
    onStateChange?.({ ...state, subscription: { ...state.subscription }, jobs: state.jobs.slice() })
  }
  const resetTo = (next: ResearchJobsPanelState): void => {
    state = next
    onStateChange?.({ ...state, subscription: { ...state.subscription }, jobs: state.jobs.slice() })
  }

  function storageKey(scopeId: string): string {
    return `${STORAGE_PREFIX}${scopeId}`
  }

  function readPersisted(scopeId: string): PersistedState {
    if (!storage) return {}
    try {
      const raw = storage.getItem(storageKey(scopeId))
      if (!raw) return {}
      const parsed: unknown = JSON.parse(raw)
      if (!isRecord(parsed)) return {}
      const pendingSubmissions = Array.isArray(parsed.pendingSubmissions)
        ? parsed.pendingSubmissions.map(pendingSubmission).filter((item): item is ResearchPendingSubmission => item !== null)
        : []
      if (pendingSubmissions.length === 0 && typeof parsed.pendingKey === 'string' && parsed.pendingKey !== '') {
        pendingSubmissions.push({
          key: parsed.pendingKey,
          jobType: '',
          instId: '',
          bar: '',
          parameters: {},
          requestedAt: new Date(0).toISOString(),
          legacy: true,
        })
      }
      return {
        lastJobId: typeof parsed.lastJobId === 'string' && parsed.lastJobId !== '' ? parsed.lastJobId : undefined,
        pendingKey: pendingSubmissions.at(-1)?.key,
        pendingSubmissions: pendingSubmissions.length > 0 ? pendingSubmissions : undefined,
      }
    } catch {
      return {}
    }
  }

  function writePersisted(patch: Partial<PersistedState>): void {
    if (!storage || !activeScope) return
    try {
      const merged = { ...readPersisted(activeScope), ...patch }
      if (merged.lastJobId === undefined) delete merged.lastJobId
      if (merged.pendingSubmissions === undefined || merged.pendingSubmissions.length === 0) delete merged.pendingSubmissions
      delete merged.pendingKey
      if (merged.lastJobId === undefined && merged.pendingSubmissions === undefined) {
        storage.removeItem(storageKey(activeScope))
      } else {
        storage.setItem(storageKey(activeScope), JSON.stringify(merged))
      }
    } catch {
      // Storage may be unavailable in private browsing; the panel still works in memory.
    }
  }

  function replacePendingSubmissions(next: ResearchPendingSubmission[]): void {
    const deduplicated = next.filter((item, index) => next.findIndex(candidate => candidate.key === item.key) === index)
    publish({ pendingSubmissions: deduplicated, pendingKey: deduplicated.at(-1)?.key ?? '' })
    writePersisted({ pendingSubmissions: deduplicated.length > 0 ? deduplicated : undefined })
  }

  function rememberPending(item: ResearchPendingSubmission): void {
    replacePendingSubmissions([
      ...state.pendingSubmissions.filter(existing => existing.key !== item.key),
      item,
    ])
  }

  function clearPending(key: string): void {
    replacePendingSubmissions(state.pendingSubmissions.filter(item => item.key !== key))
  }

  function rememberJob(jobId: string): void {
    writePersisted({ lastJobId: jobId })
  }

  function stopSubscription(): void {
    const unsubscribeCurrent = unsubscribe
    unsubscribe = null
    unsubscribeCurrent?.()
  }

  function clearTerminalRefreshes(): void {
    for (const timer of terminalRefreshTimers) clearTimeout(timer)
    terminalRefreshTimers.clear()
    terminalRefreshAttempts.clear()
    terminalRefreshed.clear()
    terminalRefreshInFlight.clear()
  }

  function updateSubscription(next: SubscriptionState): void {
    publish({
      subscription: {
        status: next.status,
        attempt: next.attempt,
        lastError: next.lastError,
      },
    })
  }

  function currentScopeId(): string | null {
    const current = scope()
    return current ? `${current.username}:${current.accountId}` : null
  }

  function ensureScope(): boolean {
    const scopeId = currentScopeId()
    if (scopeId === null) {
      publish({ error: '登录会话已失效，请重新登录。' })
      return false
    }
    if (scopeId !== activeScope) syncScope()
    return activeScope !== null
  }

  function applyEvent(jobId: string, event: ResearchJobEvent): void {
    if (state.selected?.jobId !== jobId) return
    const data = event.data
    if (!isRecord(data)) return
    if (typeof data.jobId === 'string' && data.jobId !== jobId) return
    try {
      const complete = normalizeResearchJob(data)
      publish({ selected: complete, jobs: upsertJob(state.jobs, complete) })
      if (isTerminalResearchJobStatus(complete.status)) {
        rememberJob(complete.jobId)
        scheduleTerminalRefresh(complete.jobId)
        return
      }
    } catch {
      const patch: Partial<ResearchJob> = {}
      if (isResearchJobStatus(data.status)) patch.status = data.status
      if (typeof data.progress === 'number' && Number.isFinite(data.progress)
        && data.progress >= 0 && data.progress <= 100) patch.progress = data.progress
      if (data.result !== undefined) patch.result = data.result
      if (Object.keys(patch).length > 0) {
        publish({ selected: { ...state.selected, ...patch } })
      }
    }
    const status = state.selected?.status
    const type = typeof event.type === 'string' ? event.type.toLowerCase() : ''
    if (status && (isTerminalResearchJobStatus(status) || type === 'result' || type === 'completed')) {
      scheduleTerminalRefresh(jobId)
    }
  }

  function applySnapshot(jobId: string, snapshot: ResearchJobSnapshot): void {
    if (state.selected?.jobId !== jobId) return
    const status = typeof snapshot.status === 'string' && snapshot.status !== '' ? snapshot.status : null
    if (status === null) return
    const progress = typeof snapshot.progress === 'number' && Number.isFinite(snapshot.progress)
      ? Math.min(100, Math.max(0, snapshot.progress)) : null
    const patch: Partial<ResearchJob> = {}
    if (isResearchJobStatus(status)) patch.status = status
    if (progress !== null) patch.progress = progress
    if (snapshot.result !== undefined) patch.result = snapshot.result
    publish({ selected: { ...state.selected, ...patch } })
    if (isTerminalResearchJobStatus(status)) {
      scheduleTerminalRefresh(jobId)
    }
  }

  function startSubscription(jobId: string): void {
    stopSubscription()
    const scopeNow = scope()
    if (!scopeNow) return
    const options: ResearchSubscriptionOptions = {
      jobId,
      environment: 'DEMO',
      accountId: scopeNow.accountId,
      getSession,
      onEvent: event => applyEvent(jobId, event),
      onSnapshot: snapshot => applySnapshot(jobId, snapshot),
      onState: next => {
        if (state.selected?.jobId === jobId) updateSubscription(next)
      },
      onError: error => {
        if (state.selected?.jobId === jobId) publish({ error: messageOf(error) })
      },
    }
    if (injectedSubscribe) {
      unsubscribe = injectedSubscribe(options)
    } else {
      hub ??= createResearchSubscriptionHub()
      unsubscribe = hub.subscribe(options)
    }
  }

  function scheduleTerminalRefresh(jobId: string, delay = 0): void {
    const selected = state.selected
    if (selected?.jobId !== jobId || !isTerminalResearchJobStatus(selected.status)) return
    const marker = `${jobId}:${selected.status}`
    if (terminalRefreshed.has(marker) || terminalRefreshInFlight.has(jobId)) return
    if ((terminalRefreshAttempts.get(marker) ?? 0) >= 3) return
    const run = (): void => {
      if (currentGenerationMatches(jobId, marker)) {
        void refreshSelectedDetail(jobId, true, marker)
      }
    }
    if (delay <= 0) {
      run()
      return
    }
    const timer = setTimeout(() => {
      terminalRefreshTimers.delete(timer)
      run()
    }, delay)
    terminalRefreshTimers.add(timer)
  }

  function currentGenerationMatches(jobId: string, marker: string): boolean {
    return activeScope !== null && state.selected?.jobId === jobId
      && `${jobId}:${state.selected.status}` === marker && !terminalRefreshed.has(marker)
  }

  async function refreshSelectedDetail(jobId: string, terminal = false, marker = ''): Promise<boolean> {
    if (terminal && terminalRefreshInFlight.has(jobId)) return false
    if (terminal) terminalRefreshInFlight.add(jobId)
    const current = generation
    const sequence = ++detailSequence
    let retry = false
    let retryMarker = marker
    try {
      const response = await request(
        'GET',
        `${RESEARCH_JOBS_PATH}/${encodeURIComponent(jobId)}`,
        undefined,
        { timeout: timeoutMillis },
      )
      if (current !== generation || sequence !== detailSequence || state.selected?.jobId !== jobId) return false
      if (response.status !== 200) {
        retry = terminal
        return false
      }
      const job = normalizeResearchJob(response.data)
      const missingResult = job.status === 'SUCCEEDED' && job.result === null
      publish({ selected: job, jobs: upsertJob(state.jobs, job) })
      rememberJob(job.jobId)
      if (isTerminalResearchJobStatus(job.status)) {
        stopSubscription()
        if (missingResult) {
          retry = true
          retryMarker = `${job.jobId}:${job.status}`
          publish({ subscription: emptySubscription() })
        } else {
          terminalRefreshed.add(`${job.jobId}:${job.status}`)
          if (marker !== '') terminalRefreshAttempts.delete(marker)
        }
      }
      return !missingResult
    } catch {
      retry = terminal
      return false
    } finally {
      if (terminal) terminalRefreshInFlight.delete(jobId)
      if (retry) {
        const attempt = (terminalRefreshAttempts.get(retryMarker) ?? 0) + 1
        terminalRefreshAttempts.set(retryMarker, attempt)
        if (current === generation && attempt < 3 && currentGenerationMatches(jobId, retryMarker)) {
          scheduleTerminalRefresh(jobId, attempt * 100)
        }
      }
    }
  }

  async function select(jobId: string): Promise<boolean> {
    const normalized = jobId.trim()
    if (normalized === '') {
      publish({ error: '请输入任务编号。' })
      return false
    }
    if (!ensureScope()) return false
    clearTerminalRefreshes()
    const current = generation
    const sequence = ++detailSequence
    publish({ loading: true, error: '' })
    try {
      const response = await request(
        'GET',
        `${RESEARCH_JOBS_PATH}/${encodeURIComponent(normalized)}`,
        undefined,
        { timeout: timeoutMillis },
      )
      if (current !== generation || sequence !== detailSequence) return false
      if (response.status === 404) {
        publish({ error: '研究任务不存在或尚未落库。' })
        return false
      }
      if (response.status !== 200) {
        publish({ error: errorDetail(response.data, `研究任务读取失败（${response.status}）。`) })
        return false
      }
      const job = normalizeResearchJob(response.data)
      publish({ selected: job, jobs: upsertJob(state.jobs, job), notice: '', error: '' })
      rememberJob(job.jobId)
      if (isTerminalResearchJobStatus(job.status)) {
        stopSubscription()
        publish({ subscription: emptySubscription() })
        if (job.status === 'SUCCEEDED' && job.result === null) {
          scheduleTerminalRefresh(job.jobId, 1)
        } else {
          terminalRefreshed.add(`${job.jobId}:${job.status}`)
        }
      } else {
        startSubscription(job.jobId)
      }
      return true
    } catch (error) {
      if (current !== generation || sequence !== detailSequence) return false
      publish({ error: `研究任务读取失败：${messageOf(error)}` })
      return false
    } finally {
      if (current === generation && sequence === detailSequence) publish({ loading: false })
    }
  }

  async function refreshList(filters: ResearchJobListFilters = {}): Promise<void> {
    if (!ensureScope()) return
    const current = generation
    const sequence = ++listSequence
    publish({ loading: true })
    try {
      const query = new URLSearchParams({ limit: '20' })
      if (filters.market) query.set('market', filters.market)
      if (filters.from) query.set('from', filters.from)
      if (filters.to) query.set('to', filters.to)
      const response = await request('GET', `${RESEARCH_JOBS_PATH}?${query.toString()}`, undefined, { timeout: timeoutMillis })
      if (current !== generation || sequence !== listSequence) return
      if (response.status !== 200) {
        publish({ error: errorDetail(response.data, `研究任务列表读取失败（${response.status}）。`) })
        return
      }
      const list = normalizeResearchJobList(response.data)
      publish({ jobs: list.jobs })
    } catch (error) {
      if (current !== generation || sequence !== listSequence) return
      publish({ error: `研究任务列表读取失败：${messageOf(error)}` })
    } finally {
      if (current === generation && sequence === listSequence) publish({ loading: false })
    }
  }

  async function recoverByKey(
    rawKey: string,
    options: { automatic?: boolean; expected?: ResearchPendingSubmission } = {},
  ): Promise<boolean> {
    const key = rawKey.trim()
    if (key === '') {
      publish({ error: '请输入幂等键。' })
      return false
    }
    if (!ensureScope()) return false
    const current = generation
    const expected = options.expected ?? state.pendingSubmissions.find(item => item.key === key)
    if (expected?.legacy && options.automatic) return false
    const expectedContext = expected?.legacy ? undefined : expected
    const query = new URLSearchParams({ idempotencyKey: key, limit: '20' }).toString()
    try {
      const response = await request('GET', `${RESEARCH_JOBS_PATH}?${query}`, undefined, { timeout: timeoutMillis })
      if (current !== generation) return false
      if (response.status !== 200) {
        publish({ error: errorDetail(response.data, `按幂等键查询失败（${response.status}）。`) })
        return false
      }
      const list = normalizeResearchJobList(response.data)
      if (list.idempotencyKey !== null && list.idempotencyKey !== key) {
        publish({ error: '研究服务返回的幂等键与查询不一致，已拒绝找回。' })
        return false
      }
      const exact = list.jobs.filter(job => job.idempotencyKey === key)
      const matches = expectedContext ? exact.filter(job => sameSubmissionContext(job, expectedContext)) : exact
      if (matches.length > 1) {
        publish({ error: '同一幂等键返回多个任务，无法确定应恢复的结果。' })
        return false
      }
      const match = matches.length === 1 ? matches[0] : null
      if (!match) {
        publish({
          error: options.automatic
            ? '提交结果未知，当前上下文未找到精确任务；系统不会自动重发。'
            : expectedContext
              ? '未找到与待确认上下文完全一致的研究任务；不会选择列表中的其他任务。'
              : '未找到唯一匹配该幂等键的研究任务，请核对幂等键后重试。',
        })
        return false
      }
      publish({ jobs: matches, error: '' })
      const loaded = await select(match.jobId)
      if (current !== generation) return false
      if (!loaded) {
        publish({ error: '已找到候选任务，但详情读取失败；待确认幂等键继续保留。' })
        return false
      }
      if (state.selected?.jobId !== match.jobId || !sameSubmissionContext(state.selected, expectedContext ?? {
        key: match.idempotencyKey,
        jobType: match.jobType,
        instId: match.instId,
        bar: match.bar,
        parameters: match.parameters ?? {},
        requestedAt: match.createdAt,
      })) {
        publish({ error: '已找到候选任务，但详情读取失败或上下文不一致；待确认幂等键继续保留。' })
        return false
      }
      clearPending(key)
      publish({ notice: `已按幂等键找回任务 ${match.jobId}。`, error: '' })
      return true
    } catch (error) {
      if (current !== generation) return false
      publish({ error: `按幂等键查询失败：${messageOf(error)}（不会自动重发提交）。` })
      return false
    }
  }

  async function submit(options: ResearchJobSubmitOptions = {}): Promise<void> {
    if (state.submitting) return
    if (!ensureScope()) return
    const jobType = canonicalJobType(options.jobType ?? RESEARCH_JOB_TYPE)
    const instId = (options.instId ?? RESEARCH_INST_ID).trim().toUpperCase()
    const bar = (options.bar ?? RESEARCH_BAR).toLowerCase() === '4h'
      ? RESEARCH_BAR : (options.bar ?? RESEARCH_BAR).trim()
    const pending: ResearchPendingSubmission = {
      key: '',
      jobType,
      instId,
      bar,
      parameters: { market: instId, timeframe: bar, candleCount: 300 },
      requestedAt: new Date().toISOString(),
    }
    const unresolved = state.pendingSubmissions.find(item => samePendingContext(item, pending))
    if (unresolved) {
      publish({ error: '该市场、周期与参数组合存在结果未知的提交；仅查询找回，不会再次发送。' })
      await recoverByKey(unresolved.key, { automatic: true, expected: unresolved })
      return
    }
    const key = randomKey()
    const record = { ...pending, key }
    rememberPending(record)
    const current = generation
    publish({ submitting: true, error: '', notice: '' })
    try {
      let response: ResearchJobsHttpResponse
      try {
        response = await request(
          'POST',
          RESEARCH_JOBS_PATH,
          {
            jobType,
            instId,
            bar,
            idempotencyKey: key,
            parameters: record.parameters,
          },
          { headers: { 'Idempotency-Key': key }, timeout: timeoutMillis },
        )
      } catch {
        if (current !== generation) return
        await recoverByKey(key, { automatic: true, expected: record })
        return
      }
      if (current !== generation) return
      if (response.status === 200 || response.status === 202) {
        const result = normalizeResearchJobSubmitResponse(response.data)
        if (result.idempotencyKey !== key || canonicalJobType(result.jobType) !== canonicalJobType(record.jobType)
          || result.instId !== record.instId || result.bar !== record.bar) {
          publish({ error: '研究服务返回的任务与待确认上下文不一致；未清除幂等键，也不会自动重发。' })
          return
        }
        clearPending(key)
        await select(result.jobId)
        if (current === generation) {
          publish({
            notice: result.reused || result.recovered
              ? `已按幂等键找回任务 ${result.jobId}。`
              : `研究任务已提交，任务编号 ${result.jobId}。`,
          })
        }
        return
      }
      if (response.status === 409 || response.status === 504) {
        const recovered = await recoverByKey(key, { automatic: true, expected: record })
        if (!recovered && current === generation) {
          publish({
            error: errorDetail(response.data, '提交结果未知，请按幂等键查询找回；系统不会自动重发。'),
          })
        }
        return
      }
      if (response.status === 400 || response.status === 403 || response.status === 422) {
        clearPending(key)
        publish({ error: errorDetail(response.data, `研究任务提交被拒绝（${response.status}）。`) })
        return
      }
      publish({ error: errorDetail(response.data, `研究任务提交失败（${response.status}），未自动重发。`) })
    } catch (error) {
      if (current === generation) publish({ error: `研究任务提交失败：${messageOf(error)}` })
    } finally {
      if (current === generation) publish({ submitting: false })
    }
  }

  async function cancel(): Promise<void> {
    const job = state.selected
    if (!job || state.cancelling || isTerminalResearchJobStatus(job.status)) return
    if (!ensureScope()) return
    const current = generation
    publish({ cancelling: true, error: '', notice: '' })
    try {
      const response = await request(
        'POST',
        `${RESEARCH_JOBS_PATH}/${encodeURIComponent(job.jobId)}/cancel`,
        { reason: 'web-user' },
        { timeout: timeoutMillis },
      )
      if (current !== generation || state.selected?.jobId !== job.jobId) return
      if (response.status === 200) {
        const result = normalizeResearchJobCancelResponse(response.data)
        publish({
          selected: {
            ...state.selected,
            status: result.status,
            cancelRequested: result.cancelRequested,
          },
          notice: result.accepted ? '已提交取消请求，等待 Worker 停止。' : '任务已处于不可取消状态。',
          error: '',
        })
        if (isTerminalResearchJobStatus(result.status)) stopSubscription()
        await refreshSelectedDetail(job.jobId)
        return
      }
      if (response.status === 409) {
        publish({ error: errorDetail(response.data, '任务已结束，无法取消。') })
        await refreshSelectedDetail(job.jobId)
        return
      }
      publish({ error: errorDetail(response.data, `取消请求失败（${response.status}）。`) })
    } catch (error) {
      if (current === generation) publish({ error: `取消请求失败：${messageOf(error)}` })
    } finally {
      if (current === generation) publish({ cancelling: false })
    }
  }

  function syncScope(): boolean {
    const nextScopeId = currentScopeId()
    if (nextScopeId === activeScope) return false
    stopSubscription()
    hub?.closeAll()
    hub = null
    ++generation
    ++listSequence
    ++detailSequence
    clearTerminalRefreshes()
    activeScope = nextScopeId
    const persisted = nextScopeId ? readPersisted(nextScopeId) : {}
    resetTo({
      ...initialState(),
      pendingKey: persisted.pendingKey ?? '',
      pendingSubmissions: persisted.pendingSubmissions?.map(item => ({ ...item, parameters: { ...item.parameters } })) ?? [],
    })
    return true
  }

  async function initialize(): Promise<void> {
    syncScope()
    if (activeScope === null) return
    const persisted = readPersisted(activeScope)
    await refreshList()
    let recovered = false
    for (const pending of persisted.pendingSubmissions ?? []) {
      if (await recoverByKey(pending.key, { automatic: true, expected: pending })) recovered = true
    }
    if (!recovered && persisted.lastJobId) await select(persisted.lastJobId)
  }

  function dispose(): void {
    stopSubscription()
    hub?.closeAll()
    hub = null
    ++generation
    ++listSequence
    ++detailSequence
    clearTerminalRefreshes()
    activeScope = null
    resetTo(initialState())
  }

  return {
    initialize,
    syncScope,
    refreshList,
    select,
    submit,
    recoverByKey: key => recoverByKey(key),
    cancel,
    dispose,
    getState: () => ({ ...state, subscription: { ...state.subscription }, jobs: state.jobs.slice() }),
  }
}
