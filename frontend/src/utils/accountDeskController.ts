import { getCurrentUser } from './authSession.js'
import { isAccountSnapshot } from './phaseOne.js'
import {
  QuantTransportError,
  createLatestRequestCoordinator,
  createQuantRequestClient,
  createQuantScope,
  quantPath,
} from './quantRequest.ts'
import type { TradingEnvironment } from '../types/income.ts'
import type {
  AuthSnapshot,
  HttpTransport,
  QuantRequestClient,
  QuantScope,
  SessionUser,
  TimerHandle,
} from '../types/transport.ts'

export interface AccountDeskPosition {
  instId: string
  posSide: string
  marginMode: string
  volume: number
  averagePrice: number | null
  unrealizedPnl: number | null
  quoteTime: string | number | null
  [field: string]: unknown
}

export interface AccountDeskPendingOrder {
  orderId: string
  instId: string
  direction: 'LONG' | 'SHORT' | 'UNKNOWN'
  reduceOnly?: boolean
  type?: string
  status: string
  price: number | null
  averageFillPrice: number | null
  volume: number
  traded: number
  updatedAt: string | number | null
  [field: string]: unknown
}

export interface AccountDeskSnapshot {
  environment: TradingEnvironment
  at: number
  connection: { environment: TradingEnvironment; connected: true; [field: string]: unknown }
  account: {
    valuationComplete?: boolean
    equity: number | null
    available: number | null
    frozen: number | null
    unrealizedPnl: number | null
    [field: string]: unknown
  }
  positions: AccountDeskPosition[]
  pending: AccountDeskPendingOrder[]
  possiblyTruncated?: boolean
  pendingLimitReached?: boolean
  historyLimitReached?: boolean
  [field: string]: unknown
}

export interface AccountDeskState {
  snapshot: AccountDeskSnapshot | null
  failure: string
  loading: boolean
}

export interface AccountDeskControllerDependencies {
  onChange?: (state: AccountDeskState) => void
  transport?: HttpTransport
  getSession?: () => AuthSnapshot
  createClient?: (scope: QuantScope) => QuantRequestClient
  scheduleTimer?: (callback: () => void, delayMillis: number) => TimerHandle
  pollMillis?: number
  expiryMillis?: number
  requestTimeoutMillis?: number
}

export interface AccountDeskController {
  load(environment: TradingEnvironment): Promise<void>
  dispose(): void
  getState(): AccountDeskState
}

function validSnapshot(source: unknown, environment: TradingEnvironment): source is AccountDeskSnapshot {
  return isAccountSnapshot(source, environment.toLowerCase())
    && (source as { environment?: unknown }).environment === environment
}

const defaultTimer = (callback: () => void, delayMillis: number): TimerHandle => {
  const handle = globalThis.setTimeout(callback, delayMillis)
  return { cancel: () => globalThis.clearTimeout(handle) }
}

export function createAccountDeskController(
  dependencies: AccountDeskControllerDependencies = {},
): AccountDeskController {
  const {
    onChange,
    transport,
    getSession = () => ({ user: getCurrentUser() as SessionUser | null }),
    createClient = (scope) => createQuantRequestClient({ scope, transport, getSession }),
    scheduleTimer = defaultTimer,
    pollMillis = 30000,
    expiryMillis = 65000,
    requestTimeoutMillis = 30000,
  } = dependencies

  let state: AccountDeskState = { snapshot: null, failure: '', loading: false }
  let scope: QuantScope | null = null
  let client: QuantRequestClient | null = null
  let pollTimer: TimerHandle | null = null
  let expiryTimer: TimerHandle | null = null
  let disposed = false
  const requests = createLatestRequestCoordinator()

  const publish = (patch: Partial<AccountDeskState>): void => {
    state = { ...state, ...patch }
    onChange?.({ ...state })
  }
  const clearTimer = (timer: TimerHandle | null): null => {
    timer?.cancel()
    return null
  }
  const clearTimers = (): void => {
    pollTimer = clearTimer(pollTimer)
    expiryTimer = clearTimer(expiryTimer)
  }
  const scheduleExpiry = (): void => {
    expiryTimer = clearTimer(expiryTimer)
    expiryTimer = scheduleTimer(() => {
      expiryTimer = null
      if (!disposed) publish({ snapshot: null, failure: '账户快照已过期，等待重新同步。' })
    }, expiryMillis)
  }
  const schedulePoll = (): void => {
    pollTimer = clearTimer(pollTimer)
    pollTimer = scheduleTimer(() => {
      pollTimer = null
      void readCurrent(false)
    }, pollMillis)
  }

  async function readCurrent(reset: boolean): Promise<void> {
    if (disposed || !scope || !client) return
    const activeScope = scope
    const activeClient = client
    const ticket = requests.begin()
    if (reset) {
      publish({ snapshot: null, failure: '', loading: true })
    } else {
      publish({ loading: true })
    }
    let terminalScopeFailure = false
    try {
      const snapshot = await activeClient.read(
        quantPath(activeScope.environment, 'overview'),
        value => validSnapshot(value, activeScope.environment),
        { signal: ticket.controller.signal, timeout: requestTimeoutMillis },
      )
      if (!requests.isCurrent(ticket) || !activeClient.isCurrent()) return
      publish({ snapshot, failure: '', loading: false })
      scheduleExpiry()
    } catch (error) {
      if (!requests.isCurrent(ticket)) return
      if (error instanceof QuantTransportError && ['ABORTED', 'STALE_SCOPE'].includes(error.code)) {
        terminalScopeFailure = error.code === 'STALE_SCOPE'
        if (terminalScopeFailure) {
          expiryTimer = clearTimer(expiryTimer)
          publish({ snapshot: null, failure: '账户会话已变化，请重新登录。', loading: false })
        }
        return
      }
      expiryTimer = clearTimer(expiryTimer)
      publish({
        snapshot: null,
        failure: '账户快照不可用，请检查对应环境的凭证和连接。',
        loading: false,
      })
    } finally {
      if (requests.isCurrent(ticket)) requests.finish(ticket)
      if (!disposed && activeScope === scope && !terminalScopeFailure) schedulePoll()
    }
  }

  const load = async (environment: TradingEnvironment): Promise<void> => {
    if (disposed) return
    clearTimers()
    requests.cancel()
    scope = createQuantScope(environment, getSession().user)
    client = scope ? createClient(scope) : null
    if (!scope || !client) {
      publish({ snapshot: null, failure: '当前会话无权读取该账户环境。', loading: false })
      return
    }
    await readCurrent(true)
  }

  return {
    load,
    dispose() {
      if (disposed) return
      disposed = true
      clearTimers()
      requests.cancel()
      scope = null
      client = null
      publish({ snapshot: null, failure: '', loading: false })
    },
    getState: () => ({ ...state }),
  }
}
