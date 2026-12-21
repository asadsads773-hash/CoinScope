import type { TradingEnvironment } from './income.ts'

export interface SessionUser {
  accountId: string
  username?: string
  canTrade?: boolean
  canTradeDemo?: boolean
  readOnly?: boolean
  [field: string]: unknown
}

export interface AuthSnapshot {
  user: SessionUser | null
  csrfToken?: string
  ready?: boolean
  [field: string]: unknown
}

export interface QuantScope {
  environment: TradingEnvironment
  accountId: string
}

export interface TransportOptions {
  signal?: AbortSignal
  timeout?: number
}

export interface HttpRequestConfig extends TransportOptions {
  headers: Record<string, string>
  withCredentials: boolean
}

export interface HttpResponseLike<T = unknown> {
  data: T
}

export interface HttpTransport {
  get(path: string, config: HttpRequestConfig): Promise<HttpResponseLike>
  post(path: string, body: unknown, config: HttpRequestConfig): Promise<HttpResponseLike>
}

export type TransportFailureCode =
  | 'ABORTED'
  | 'TIMEOUT'
  | 'STALE_SCOPE'
  | 'UNAUTHENTICATED'
  | 'FORBIDDEN'
  | 'INVALID_RESPONSE'
  | 'HTTP'
  | 'NETWORK'

export interface QuantRequestClient {
  readonly scope: QuantScope
  isCurrent(): boolean
  readUnknown(path: string, options?: TransportOptions): Promise<unknown>
  read<T>(path: string, validate: (value: unknown) => value is T, options?: TransportOptions): Promise<T>
  write<T>(
    path: string,
    body: unknown,
    validate: (value: unknown) => value is T,
    options?: TransportOptions,
  ): Promise<T>
}

export interface LatestRequestTicket {
  id: number
  controller: AbortController
}

export interface LatestRequestCoordinator {
  begin(): LatestRequestTicket
  isCurrent(ticket: LatestRequestTicket): boolean
  finish(ticket: LatestRequestTicket): void
  cancel(): void
}

export interface SSEMessage {
  id: string | null
  event: string
  data: string
  retry: number | null
}

export interface ResearchJobEvent {
  id: string | null
  sequence: number | null
  type: string
  data: unknown
  receivedAt: number
}

export interface ResearchJobSnapshot {
  jobId: string
  status: string
  result?: unknown
  error?: string | null
  events?: ResearchJobEventPayload[]
  [field: string]: unknown
}

export interface ResearchJobEventPayload {
  id?: string | number | null
  sequence?: number | null
  type?: string
  event?: string
  data?: unknown
  [field: string]: unknown
}

export type SubscriptionStatus =
  | 'connecting'
  | 'streaming'
  | 'retrying'
  | 'polling'
  | 'stopped'
  | 'failed'

export interface SubscriptionState {
  status: SubscriptionStatus
  attempt: number
  lastError: string | null
}

export interface TimerHandle {
  cancel(): void
}

export interface SubscriptionScheduler {
  setTimeout(callback: () => void, delayMillis: number): TimerHandle
}

export interface ResearchSubscriptionOptions {
  jobId: string
  environment: TradingEnvironment
  accountId?: string
  onEvent(event: ResearchJobEvent): void
  onSnapshot?(snapshot: ResearchJobSnapshot): void
  onState?(state: SubscriptionState): void
  onError?(error: Error): void
  fetchImpl?: typeof fetch
  getSession?: () => AuthSnapshot
  getSessionGeneration?: () => number
  onUnauthorized?: () => void
  onForbidden?: () => void | Promise<void>
  connectTimeoutMillis?: number
  idleTimeoutMillis?: number
  backoffMillis?: readonly number[]
  pollIntervalMillis?: number
  maxStreamFailures?: number
  scheduler?: SubscriptionScheduler
  scopeWatcher?: (callback: () => void) => () => void
  now?: () => number
  basePath?: string
  jobPath?: string
}

export interface ResearchSubscription {
  readonly key: string
  start(): void
  stop(): void
  done: Promise<void>
}

export interface ResearchSubscriptionHub {
  subscribe(options: ResearchSubscriptionOptions): () => void
  closeAll(): void
  activeCount(): number
}
