import api from './api.js'
import { getCurrentUser } from './authSession.js'
import type { TradingEnvironment } from '../types/income.ts'
import type {
  AuthSnapshot,
  HttpRequestConfig,
  HttpTransport,
  LatestRequestCoordinator,
  LatestRequestTicket,
  QuantRequestClient,
  QuantScope,
  SessionUser,
  TransportFailureCode,
  TransportOptions,
} from '../types/transport.ts'

const DEFAULT_TIMEOUT_MILLIS = 12000
const QUANT_PREFIX: Record<TradingEnvironment, string> = {
  DEMO: '/quant/live',
  REAL: '/quant/real',
}

export class QuantTransportError extends Error {
  readonly code: TransportFailureCode
  readonly status: number | null
  readonly cause: unknown

  constructor(code: TransportFailureCode, message: string, status: number | null = null, cause: unknown = null) {
    super(message)
    this.name = 'QuantTransportError'
    this.code = code
    this.status = status
    this.cause = cause
  }
}

function accountId(value: unknown): string | null {
  if (value === null || typeof value !== 'object') return null
  const candidate = (value as { accountId?: unknown }).accountId
  return typeof candidate === 'string' && candidate.trim().length > 0 ? candidate : null
}

function allowed(environment: TradingEnvironment, user: SessionUser | null): boolean {
  if (!user || !accountId(user)) return false
  if (environment === 'REAL') return user.canTrade === true && user.readOnly !== true
  return user.canTrade === true || user.canTradeDemo === true
}

export function createQuantScope(
  environment: TradingEnvironment,
  user: SessionUser | null,
): QuantScope | null {
  if (!allowed(environment, user) || !user) return null
  return { environment, accountId: user.accountId }
}

export function isQuantScopeCurrent(scope: QuantScope, user: SessionUser | null): boolean {
  return allowed(scope.environment, user) && user?.accountId === scope.accountId
}

export function quantPath(environment: TradingEnvironment, endpoint: string): string {
  if (!Object.hasOwn(QUANT_PREFIX, environment)) {
    throw new QuantTransportError('INVALID_RESPONSE', '量化账户环境无效。')
  }
  const suffix = endpoint.trim().replace(/^\/+/, '')
  if (!suffix || suffix.includes('://') || suffix.split('/').some(part => part === '..')) {
    throw new QuantTransportError('INVALID_RESPONSE', '量化接口路径无效。')
  }
  return `${QUANT_PREFIX[environment]}/${suffix}`
}

function failure(code: TransportFailureCode, message: string, status: number | null = null, cause: unknown = null) {
  return new QuantTransportError(code, message, status, cause)
}

function responseStatus(error: unknown): number | null {
  if (error === null || typeof error !== 'object') return null
  const value = (error as { response?: { status?: unknown } }).response?.status
  return typeof value === 'number' && Number.isInteger(value) ? value : null
}

function normalizeFailure(error: unknown, signal?: AbortSignal, timedOut = false): QuantTransportError {
  if (error instanceof QuantTransportError) return error
  if (signal?.aborted || timedOut) {
    return failure(timedOut ? 'TIMEOUT' : 'ABORTED', timedOut ? '请求超时，未自动重试。' : '请求已取消。', null, error)
  }
  const status = responseStatus(error)
  if (status === 401) return failure('UNAUTHENTICATED', '登录会话已失效。', status, error)
  if (status === 403) return failure('FORBIDDEN', '当前账号无权执行此请求。', status, error)
  const code = error !== null && typeof error === 'object'
    ? String((error as { code?: unknown }).code ?? '')
    : ''
  if (code === 'ERR_CANCELED' || code === 'ABORT_ERR') {
    return failure('ABORTED', '请求已取消。', status, error)
  }
  if (code === 'ECONNABORTED' || code === 'ETIMEDOUT') {
    return failure('TIMEOUT', '请求超时，未自动重试。', status, error)
  }
  if (code === 'ERR_BAD_RESPONSE' || status !== null) {
    return failure('HTTP', '量化服务响应失败。', status, error)
  }
  return failure('NETWORK', '量化服务暂不可用。', null, error)
}

export interface QuantRequestClientOptions {
  scope: QuantScope
  transport?: HttpTransport
  getSession?: () => AuthSnapshot
  defaultTimeoutMillis?: number
}

export function createQuantRequestClient(options: QuantRequestClientOptions): QuantRequestClient {
  const {
    scope,
    transport = api as unknown as HttpTransport,
    getSession = () => ({ user: getCurrentUser() as SessionUser | null }),
    defaultTimeoutMillis = DEFAULT_TIMEOUT_MILLIS,
  } = options

  const isCurrent = (): boolean => isQuantScopeCurrent(scope, getSession().user)
  const ensureCurrent = (): void => {
    if (!isCurrent()) throw failure('STALE_SCOPE', '登录账号、权限或账户环境已变化。')
  }
  const config = (requestOptions: TransportOptions = {}): HttpRequestConfig => ({
    signal: requestOptions.signal,
    timeout: requestOptions.timeout ?? defaultTimeoutMillis,
    withCredentials: true,
    headers: {
      Accept: 'application/json',
      'X-Session-Account': scope.accountId,
    },
  })
  const execute = async <T>(
    method: 'read' | 'write',
    path: string,
    value: unknown,
    validate: (input: unknown) => input is T,
    requestOptions?: TransportOptions,
  ): Promise<T> => {
    ensureCurrent()
    const requestConfig = config(requestOptions)
    let response
    try {
      response = method === 'read'
        ? await transport.get(path, requestConfig)
        : await transport.post(path, value, requestConfig)
    } catch (error) {
      throw normalizeFailure(error, requestConfig.signal)
    }
    if (requestConfig.signal?.aborted) throw failure('ABORTED', '请求已取消。')
    ensureCurrent()
    if (!validate(response.data)) throw failure('INVALID_RESPONSE', '量化请求响应不完整或与账户环境不符。')
    return response.data
  }

  return {
    scope,
    isCurrent,
    readUnknown: (path, requestOptions) => execute(
      'read',
      path,
      null,
      (value): value is unknown => value !== undefined,
      requestOptions,
    ),
    read: (path, validate, requestOptions) => execute('read', path, null, validate, requestOptions),
    write: (path, body, validate, requestOptions) => execute('write', path, body, validate, requestOptions),
  }
}

export function createLatestRequestCoordinator(): LatestRequestCoordinator {
  let generation = 0
  let active: LatestRequestTicket | null = null
  const cancel = (): void => {
    generation++
    active?.controller.abort()
    active = null
  }
  return {
    begin() {
      active?.controller.abort()
      const ticket = { id: ++generation, controller: new AbortController() }
      active = ticket
      return ticket
    },
    isCurrent(ticket) {
      return active?.id === ticket.id && ticket.id === generation && !ticket.controller.signal.aborted
    },
    finish(ticket) {
      if (active?.id === ticket.id) active = null
    },
    cancel,
  }
}
