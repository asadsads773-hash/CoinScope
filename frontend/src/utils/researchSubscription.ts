import { authSession, expireSession, getSessionGeneration, refreshSession } from './authSession.js'
import { createSSEParser } from './sseParser.ts'
import { watch } from 'vue'
import type {
  AuthSnapshot,
  ResearchJobEvent,
  ResearchJobEventPayload,
  ResearchJobSnapshot,
  ResearchSubscription,
  ResearchSubscriptionHub,
  ResearchSubscriptionOptions,
  SSEMessage,
  SubscriptionScheduler,
  SubscriptionState,
  SubscriptionStatus,
  TimerHandle,
} from '../types/transport.ts'

const DEFAULT_BACKOFF = [1000, 2000, 4000, 8000, 15000] as const
const DEFAULT_CONNECT_TIMEOUT = 15000
const DEFAULT_IDLE_TIMEOUT = 45000
const DEFAULT_POLL_INTERVAL = 5000
const DEFAULT_MAX_FAILURES = 3
const FALLBACK_STATUSES = new Set([404, 405, 501])
const TERMINAL_STATUSES = new Set(['SUCCEEDED', 'COMPLETED', 'FAILED', 'CANCELLED', 'CANCELED'])
const TERMINAL_EVENTS = new Set(['completed', 'complete', 'succeeded', 'failed', 'cancelled', 'canceled', 'done'])

type Outcome =
  | { kind: 'terminal' }
  | { kind: 'fallback'; error: Error }
  | { kind: 'fatal'; error: Error }
  | { kind: 'ended'; error: Error | null }
  | { kind: 'scope' }

type UnknownRecord = Record<string, unknown>

const defaultScheduler: SubscriptionScheduler = {
  setTimeout(callback, delayMillis) {
    const handle = globalThis.setTimeout(callback, delayMillis)
    return {
      cancel() {
        globalThis.clearTimeout(handle)
      },
    }
  },
}

function isRecord(value: unknown): value is UnknownRecord {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function messageOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error)
}

function sessionProvider(options: ResearchSubscriptionOptions): () => AuthSnapshot {
  return options.getSession ?? (() => authSession.value as AuthSnapshot)
}

function allowed(user: NonNullable<AuthSnapshot['user']>, environment: ResearchSubscriptionOptions['environment']): boolean {
  if (environment === 'REAL') return user.canTrade === true && user.readOnly !== true
  return user.canTrade === true || user.canTradeDemo === true
}

function accountFrom(options: ResearchSubscriptionOptions): string | null {
  return options.accountId ?? sessionProvider(options)().user?.accountId ?? null
}

class ResearchSubscriptionError extends Error {
  readonly status: number | null
  readonly timeout: boolean
  readonly fatal: boolean

  constructor(message: string, status: number | null = null, timeout = false, fatal = false) {
    super(message)
    this.name = 'ResearchSubscriptionError'
    this.status = status
    this.timeout = timeout
    this.fatal = fatal
  }
}

function parseData(raw: string): unknown {
  if (raw === '') return ''
  try {
    return JSON.parse(raw)
  } catch {
    return raw
  }
}

function numericSequence(value: unknown): number | null {
  return typeof value === 'number' && Number.isInteger(value) && value >= 0 ? value : null
}

function sseEvent(message: SSEMessage, receivedAt: number): ResearchJobEvent {
  const data = parseData(message.data)
  const payloadSequence = isRecord(data) ? numericSequence(data.sequence) : null
  const idSequence = message.id !== null && /^\d+$/.test(message.id) ? Number(message.id) : null
  return {
    id: message.id,
    sequence: payloadSequence ?? idSequence,
    type: message.event || 'message',
    data,
    receivedAt,
  }
}

function snapshotEvent(payload: ResearchJobEventPayload, receivedAt: number): ResearchJobEvent {
  const id = payload.id === undefined || payload.id === null ? null : String(payload.id)
  const sequence = numericSequence(payload.sequence)
    ?? (id !== null && /^\d+$/.test(id) ? Number(id) : null)
  const data = Object.hasOwn(payload, 'data') ? payload.data : payload
  const type = typeof payload.type === 'string' ? payload.type
    : typeof payload.event === 'string' ? payload.event : 'message'
  return { id, sequence, type, data, receivedAt }
}

function terminalEvent(event: ResearchJobEvent): boolean {
  const type = event.type.toLowerCase().split('.').at(-1) ?? event.type.toLowerCase()
  if (TERMINAL_EVENTS.has(type)) return true
  if (!isRecord(event.data)) return false
  if (event.data.terminal === true) return true
  return typeof event.data.status === 'string'
    && TERMINAL_STATUSES.has(event.data.status.toUpperCase())
}

function terminalSnapshot(snapshot: ResearchJobSnapshot): boolean {
  return TERMINAL_STATUSES.has(snapshot.status.toUpperCase())
}

export function createResearchJobSubscription(
  options: ResearchSubscriptionOptions,
): ResearchSubscription {
  const getSession = sessionProvider(options)
  const readSessionGeneration = options.getSessionGeneration ?? getSessionGeneration
  const fetchImpl = options.fetchImpl ?? globalThis.fetch.bind(globalThis)
  const scheduler = options.scheduler ?? defaultScheduler
  const watchScope = options.scopeWatcher ?? (callback => watch(
    () => authSession.value.user,
    callback,
    { flush: 'sync' },
  ))
  const now = options.now ?? Date.now
  const accountId = accountFrom(options)
  const sessionGeneration = readSessionGeneration()
  const sessionCurrent = (): boolean => readSessionGeneration() === sessionGeneration
  const basePath = (options.basePath ?? '/api').replace(/\/+$/, '')
  const rawJobPath = (options.jobPath ?? '/quant/research/jobs').replace(/\/+$/, '')
  const jobPath = rawJobPath.startsWith('/') ? rawJobPath : `/${rawJobPath}`
  const encodedJob = encodeURIComponent(options.jobId)
  const eventsUrl = `${basePath}${jobPath}/${encodedJob}/events`
  const jobUrl = `${basePath}${jobPath}/${encodedJob}`
  const backoff = options.backoffMillis ?? DEFAULT_BACKOFF
  const connectTimeout = options.connectTimeoutMillis ?? DEFAULT_CONNECT_TIMEOUT
  const idleTimeout = options.idleTimeoutMillis ?? DEFAULT_IDLE_TIMEOUT
  const pollInterval = options.pollIntervalMillis ?? DEFAULT_POLL_INTERVAL
  const maxFailures = Math.max(1, options.maxStreamFailures ?? DEFAULT_MAX_FAILURES)
  const key = JSON.stringify([options.environment, accountId ?? '', jobPath, options.jobId])
  const notifyUnauthorized = options.onUnauthorized ?? expireSession
  const notifyForbidden = options.onForbidden ?? (async () => {
    if (!sessionCurrent()) return
    try {
      const session = await refreshSession(true)
      if (sessionCurrent() && !session.user) expireSession()
    } catch {
      return
    }
  })

  let started = false
  let finished = false
  let activeController: AbortController | null = null
  let stopScopeWatch: (() => void) | null = null
  let cancelTimer: (() => void) | null = null
  let cancelWait: (() => void) | null = null
  let resolveDone: () => void = () => undefined
  const done = new Promise<void>(resolve => {
    resolveDone = resolve
  })
  let lastSequence: number | null = null
  let lastEventId: string | null = null
  let lastError: string | null = null
  let currentAttempt = 0
  const seenIds = new Set<string>()
  const seenSignatures = new Set<string>()
  const orderedIds: string[] = []
  const orderedSignatures: string[] = []

  function emitState(status: SubscriptionStatus, attempt: number, error: string | null): void {
    const state: SubscriptionState = { status, attempt, lastError: error }
    try {
      options.onState?.(state)
    } catch {
      return
    }
  }

  function clearTimer(): void {
    const cancel = cancelTimer
    cancelTimer = null
    cancel?.()
  }

  function armTimer(delay: number, callback: () => void): void {
    clearTimer()
    let active = true
    const handle: TimerHandle = scheduler.setTimeout(() => {
      if (!active) return
      active = false
      cancelTimer = null
      callback()
    }, Math.max(0, delay))
    cancelTimer = () => {
      if (!active) return
      active = false
      handle.cancel()
    }
  }

  function scopeValid(): boolean {
    if (accountId === null) return false
    if (!sessionCurrent()) return false
    const user = getSession().user
    return user !== null
      && user.accountId === accountId
      && allowed(user, options.environment)
  }

  function shutdown(status: SubscriptionStatus, error: Error | null = null): void {
    if (finished) return
    finished = true
    stopScopeWatch?.()
    stopScopeWatch = null
    clearTimer()
    cancelWait?.()
    cancelWait = null
    activeController?.abort()
    activeController = null
    if (error && status === 'failed') {
      try {
        options.onError?.(error)
      } catch {
      }
    }
    emitState(status, currentAttempt, error ? messageOf(error) : lastError)
    if (!started) resolveDone()
  }

  function sleep(delayMillis: number): Promise<void> {
    if (finished) return Promise.resolve()
    return new Promise(resolve => {
      let settled = false
      const finish = (): void => {
        if (settled) return
        settled = true
        cancelWait = null
        clearTimer()
        resolve()
      }
      cancelWait = finish
      armTimer(delayMillis, finish)
    })
  }

  async function timedOperation<T>(
    controller: AbortController,
    timeoutMillis: number,
    operation: Promise<T>,
    label: string,
  ): Promise<T> {
    let rejectTimeout: (error: Error) => void = () => undefined
    const timeout = new Promise<never>((_, reject) => {
      rejectTimeout = reject
    })
    armTimer(timeoutMillis, () => {
      rejectTimeout(new ResearchSubscriptionError(`${label}超时`, null, true))
      controller.abort()
    })
    try {
      return await Promise.race([operation, timeout])
    } finally {
      clearTimer()
    }
  }

  function remember(set: Set<string>, order: string[], keyValue: string): boolean {
    if (set.has(keyValue)) return false
    set.add(keyValue)
    order.push(keyValue)
    if (order.length > 2048) {
      const oldest = order.shift()
      if (oldest !== undefined) set.delete(oldest)
    }
    return true
  }

  function acceptEvent(event: ResearchJobEvent): 'accepted' | 'duplicate' | 'scope' {
    if (finished) return 'scope'
    if (!scopeValid()) {
      shutdown('stopped')
      return 'scope'
    }
    if (isRecord(event.data)) {
      const payloadJob = typeof event.data.jobId === 'string' ? event.data.jobId : null
      if (payloadJob !== null && payloadJob !== options.jobId) {
        throw new ResearchSubscriptionError('研究任务事件与订阅任务不符', null, false, true)
      }
    }
    const hasId = event.id !== null && event.id !== ''
    if (event.sequence !== null) {
      if (lastSequence !== null && event.sequence <= lastSequence) return 'duplicate'
      lastSequence = event.sequence
    } else if (hasId) {
      if (!remember(seenIds, orderedIds, `id:${event.id}`)) return 'duplicate'
    } else {
      const signature = `payload:${event.type}:${JSON.stringify(event.data)}`
      if (!remember(seenSignatures, orderedSignatures, signature)) return 'duplicate'
    }
    if (hasId) lastEventId = event.id
    try {
      options.onEvent(event)
    } catch {
      return 'accepted'
    }
    return 'accepted'
  }

  function eventHeaders(accept: string): Record<string, string> {
    const headers: Record<string, string> = {
      Accept: accept,
      'X-Session-Account': accountId ?? '',
      'X-Session-Generation': String(sessionGeneration),
    }
    if (lastEventId) headers['Last-Event-ID'] = lastEventId
    return headers
  }

  async function authFailure(status: number): Promise<Outcome> {
    if (!scopeValid()) return { kind: 'scope' }
    if (status === 401) {
      try {
        notifyUnauthorized()
      } catch {
      }
      return { kind: 'fatal', error: new ResearchSubscriptionError('登录会话已失效', 401) }
    }
    try {
      await notifyForbidden()
    } catch {
    }
    if (!scopeValid()) return { kind: 'scope' }
    return { kind: 'fatal', error: new ResearchSubscriptionError('没有访问该研究任务的权限', 403) }
  }

  async function connectStream(): Promise<Outcome> {
    if (accountId === null || !scopeValid()) return { kind: 'scope' }
    const controller = new AbortController()
    activeController = controller
    const query = lastSequence === null ? '' : `?after=${lastSequence}`
    let response: Response
    try {
      response = await timedOperation(
        controller,
        connectTimeout,
        fetchImpl(`${eventsUrl}${query}`, {
          method: 'GET',
          credentials: 'include',
          cache: 'no-store',
          redirect: 'error',
          headers: eventHeaders('text/event-stream'),
          signal: controller.signal,
        }),
        '事件流连接',
      )
    } catch (error) {
      if (finished) return { kind: 'terminal' }
      throw error
    }
    if (finished) return { kind: 'terminal' }
    if (!scopeValid()) return { kind: 'scope' }
    if (response.status === 401 || response.status === 403) {
      await response.body?.cancel().catch(() => undefined)
      return authFailure(response.status)
    }
    if (FALLBACK_STATUSES.has(response.status)) {
      await response.body?.cancel().catch(() => undefined)
      return {
        kind: 'fallback',
        error: new ResearchSubscriptionError(`事件流接口返回 ${response.status}`, response.status),
      }
    }
    if (!response.ok) {
      await response.body?.cancel().catch(() => undefined)
      throw new ResearchSubscriptionError(`事件流接口返回 ${response.status}`, response.status)
    }
    const contentType = response.headers.get('content-type') ?? ''
    if (!contentType.toLowerCase().includes('text/event-stream') || !response.body) {
      await response.body?.cancel().catch(() => undefined)
      throw new ResearchSubscriptionError('事件流响应不是有效的 text/event-stream')
    }
    emitState('streaming', currentAttempt, lastError)
    const reader = response.body.getReader()
    let cancellation: Promise<void> | null = null
    const cancelReader = (): Promise<void> => {
      cancellation ??= reader.cancel().catch(() => undefined)
      return cancellation
    }
    controller.signal.addEventListener('abort', cancelReader, { once: true })
    const decoder = new TextDecoder()
    const parser = createSSEParser()
    let events = 0
    let ended = false
    try {
      while (!finished) {
        if (!scopeValid()) return { kind: 'scope' }
        let chunk: ReadableStreamReadResult<Uint8Array>
        try {
          chunk = await timedOperation(controller, idleTimeout, reader.read(), '事件流心跳')
        } catch (error) {
          if (finished) return { kind: 'terminal' }
          throw error
        }
        if (finished) return { kind: 'terminal' }
        if (chunk.done) {
          ended = true
          const finalText = decoder.decode()
          if (finalText) {
            for (const message of parser.push(finalText)) {
              const event = sseEvent(message, now())
              const accepted = acceptEvent(event)
              if (accepted === 'scope') return { kind: 'scope' }
              if (accepted === 'accepted') {
                events += 1
                if (terminalEvent(event)) return { kind: 'terminal' }
              }
            }
          }
          for (const message of parser.finish()) {
            const event = sseEvent(message, now())
            const accepted = acceptEvent(event)
            if (accepted === 'scope') return { kind: 'scope' }
            if (accepted === 'accepted') {
              events += 1
              if (terminalEvent(event)) return { kind: 'terminal' }
            }
          }
          break
        }
        const text = decoder.decode(chunk.value, { stream: true })
        for (const message of parser.push(text)) {
          const event = sseEvent(message, now())
          const accepted = acceptEvent(event)
          if (accepted === 'scope') return { kind: 'scope' }
          if (accepted === 'accepted') {
            events += 1
            if (terminalEvent(event)) return { kind: 'terminal' }
          }
        }
      }
      if (finished) return { kind: 'terminal' }
      return {
        kind: 'ended',
        error: ended && events > 0 ? null : new ResearchSubscriptionError('事件流已关闭'),
      }
    } finally {
      controller.signal.removeEventListener('abort', cancelReader)
      if (!ended || cancellation !== null) await cancelReader()
      try {
        reader.releaseLock()
      } catch {
      }
      if (activeController === controller) activeController = null
    }
  }

  function normalizeSnapshot(value: unknown): ResearchJobSnapshot {
    if (!isRecord(value) || typeof value.status !== 'string' || value.status.trim() === '') {
      throw new ResearchSubscriptionError('研究任务状态响应无效', null, false, true)
    }
    const candidateId = typeof value.jobId === 'string' ? value.jobId
      : typeof value.id === 'string' ? value.id : options.jobId
    if (candidateId !== options.jobId) {
      throw new ResearchSubscriptionError('研究任务状态与订阅任务不符', null, false, true)
    }
    if (value.events !== undefined && !Array.isArray(value.events)) {
      throw new ResearchSubscriptionError('研究任务事件列表无效', null, false, true)
    }
    if (Array.isArray(value.events) && !value.events.every(isRecord)) {
      throw new ResearchSubscriptionError('研究任务事件条目无效', null, false, true)
    }
    return {
      ...value,
      jobId: options.jobId,
      status: value.status,
      error: typeof value.error === 'string' ? value.error
        : value.error === null || value.error === undefined ? null : String(value.error),
      events: Array.isArray(value.events)
        ? value.events as ResearchJobEventPayload[]
        : undefined,
    }
  }

  async function pollOnce(): Promise<Outcome> {
    if (!scopeValid()) return { kind: 'scope' }
    const controller = new AbortController()
    activeController = controller
    try {
      const response = await timedOperation(
        controller,
        connectTimeout,
        fetchImpl(jobUrl, {
          method: 'GET',
          credentials: 'include',
          cache: 'no-store',
          redirect: 'error',
          headers: eventHeaders('application/json'),
          signal: controller.signal,
        }),
        '任务状态读取',
      )
      if (finished) return { kind: 'terminal' }
      if (!scopeValid()) return { kind: 'scope' }
      if (response.status === 401 || response.status === 403) {
        await response.body?.cancel().catch(() => undefined)
        return authFailure(response.status)
      }
      if (!response.ok) {
        await response.body?.cancel().catch(() => undefined)
        throw new ResearchSubscriptionError(`研究任务状态接口返回 ${response.status}`, response.status)
      }
      const contentType = response.headers.get('content-type') ?? ''
      if (!contentType.toLowerCase().includes('application/json')) {
        await response.body?.cancel().catch(() => undefined)
        throw new ResearchSubscriptionError('研究任务状态响应不是 JSON')
      }
      const payload = await timedOperation(controller, connectTimeout, response.json(), '任务状态解析')
      const snapshot = normalizeSnapshot(payload)
      if (!scopeValid()) return { kind: 'scope' }
      let terminal = terminalSnapshot(snapshot)
      for (const item of snapshot.events ?? []) {
        const event = snapshotEvent(item, now())
        const accepted = acceptEvent(event)
        if (accepted === 'scope') return { kind: 'scope' }
        if (accepted === 'accepted') terminal ||= terminalEvent(event)
      }
      try {
        options.onSnapshot?.(snapshot)
      } catch {
        return { kind: 'ended', error: null }
      }
      return terminal ? { kind: 'terminal' } : { kind: 'ended', error: null }
    } catch (error) {
      if (finished) return { kind: 'terminal' }
      throw error
    } finally {
      clearTimer()
      if (activeController === controller) activeController = null
    }
  }

  async function pollLoop(initialError: Error): Promise<void> {
    let failures = 0
    lastError = messageOf(initialError)
    while (!finished) {
      currentAttempt = failures
      emitState('polling', failures, lastError)
      if (finished) return
      try {
        const outcome = await pollOnce()
        if (finished) return
        if (outcome.kind === 'scope') {
          shutdown('stopped')
          return
        }
        if (outcome.kind === 'terminal') {
          shutdown('stopped')
          return
        }
        if (outcome.kind === 'fatal') {
          shutdown('failed', outcome.error)
          return
        }
        failures = 0
        lastError = null
        await sleep(pollInterval)
      } catch (error) {
        if (finished) return
        if (error instanceof ResearchSubscriptionError && error.fatal) {
          shutdown('failed', error)
          return
        }
        failures += 1
        lastError = messageOf(error)
        const multiplier = 2 ** Math.min(failures - 1, 5)
        await sleep(Math.min(60000, pollInterval * multiplier))
      }
    }
  }

  async function run(): Promise<void> {
    if (accountId === null || !scopeValid()) {
      const error = new ResearchSubscriptionError('登录账户或环境无权订阅该研究任务')
      currentAttempt = 0
      shutdown('failed', error)
      return
    }
    let failures = 0
    while (!finished) {
      currentAttempt = failures
      if (failures === 0) emitState('connecting', failures, lastError)
      if (finished) return
      let outcome: Outcome
      try {
        outcome = await connectStream()
        if (finished) return
        if (outcome.kind === 'terminal') {
          shutdown('stopped')
          return
        }
        if (outcome.kind === 'fatal') {
          shutdown('failed', outcome.error)
          return
        }
        if (outcome.kind === 'scope') {
          shutdown('stopped')
          return
        }
        if (outcome.kind === 'fallback') {
          await pollLoop(outcome.error)
          return
        }
        lastError = outcome.error ? messageOf(outcome.error) : '事件流已断开'
      } catch (error) {
        if (finished) return
        if (error instanceof ResearchSubscriptionError && error.fatal) {
          shutdown('failed', error)
          return
        }
        lastError = messageOf(error)
      }
      failures += 1
      currentAttempt = failures
      if (failures >= maxFailures) {
        await pollLoop(new ResearchSubscriptionError(lastError))
        return
      }
      emitState('retrying', failures, lastError)
      const delay = backoff[Math.min(failures - 1, Math.max(0, backoff.length - 1))] ?? 1000
      await sleep(delay)
    }
  }

  return {
    key,
    start() {
      if (started || finished) return
      started = true
      stopScopeWatch = watchScope(() => {
        if (!finished && !scopeValid()) shutdown('stopped')
      })
      void run().catch(() => undefined).finally(resolveDone)
    },
    stop() {
      shutdown('stopped')
    },
    done,
  }
}

interface HubEntry {
  options: ResearchSubscriptionOptions
  listeners: Map<symbol, ResearchSubscriptionOptions>
  subscription: ResearchSubscription | null
}

function broadcast(
  entry: HubEntry,
  name: 'onEvent' | 'onSnapshot' | 'onState' | 'onError',
  value: unknown,
): void {
  for (const listener of entry.listeners.values()) {
    const callback = listener[name]
    if (typeof callback !== 'function') continue
    try {
      callback(value as never)
    } catch {
    }
  }
}

export function createResearchSubscriptionHub(
  factory: (options: ResearchSubscriptionOptions) => ResearchSubscription = createResearchJobSubscription,
): ResearchSubscriptionHub {
  const entries = new Map<string, HubEntry>()

  return {
    subscribe(options) {
      const accountId = accountFrom(options) ?? ''
      const hubKey = JSON.stringify([options.environment, accountId, options.jobPath ?? '/quant/research/jobs', options.jobId])
      let entry = entries.get(hubKey)
      if (!entry) {
        const created: HubEntry = { options, listeners: new Map(), subscription: null }
        const sharedOptions: ResearchSubscriptionOptions = {
          ...options,
          onEvent(event) {
            broadcast(created, 'onEvent', event)
          },
          onSnapshot(snapshot) {
            broadcast(created, 'onSnapshot', snapshot)
          },
          onState(state) {
            broadcast(created, 'onState', state)
            if ((state.status === 'stopped' || state.status === 'failed')
              && entries.get(hubKey) === created) {
              entries.delete(hubKey)
              created.listeners.clear()
            }
          },
          onError(error) {
            broadcast(created, 'onError', error)
          },
        }
        created.subscription = factory(sharedOptions)
        entry = created
        entries.set(hubKey, created)
      }
      const token = Symbol(hubKey)
      entry.listeners.set(token, options)
      if (entry.listeners.size === 1) entry.subscription?.start()
      let active = true
      return () => {
        if (!active) return
        active = false
        entry?.listeners.delete(token)
        if (entry && entry.listeners.size === 0) {
          if (entries.get(hubKey) === entry) entries.delete(hubKey)
          entry.subscription?.stop()
        }
      }
    },
    closeAll() {
      const current = Array.from(entries.values())
      entries.clear()
      for (const entry of current) entry.subscription?.stop()
    },
    activeCount() {
      return entries.size
    },
  }
}
