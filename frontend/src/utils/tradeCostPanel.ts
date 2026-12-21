import type {
  TradeCostPanelReport,
  TradeCostPanelState,
  TradingEnvironment,
} from '../types/income.ts'
import {
  defaultTradeCostIndex,
  isCompleteTradeCosts,
  isTradeCostEnvelope,
  tradeCostAudit,
} from './tradeCosts.ts'
import { quantPath } from './quantRequest.ts'

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)

export const TRADE_COST_TIMEOUT_MILLIS = 45000

function responsePayload(response: unknown): unknown {
  return isRecord(response) ? response.data : undefined
}

export function normalizeTradeCostData(
  data: unknown,
  environment: TradingEnvironment,
): TradeCostPanelReport {
  if (!isTradeCostEnvelope(data, environment)) throw Error('交易成本响应无效')
  if (data.complete) {
    if (!isCompleteTradeCosts(data, environment)) throw Error('交易成本响应不完整')
    return data
  }
  return {
    complete: false,
    environment: data.environment,
    currency: data.currency,
    scope: data.scope,
    from: data.from,
    asOf: data.asOf,
    message: typeof data.message === 'string' && data.message
      ? data.message
      : '交易成本账单未完整读取，金额已隐藏。',
    audit: tradeCostAudit(data),
  }
}

export function normalizeTradeCostResponse(
  response: unknown,
  environment: TradingEnvironment,
): TradeCostPanelReport {
  return normalizeTradeCostData(responsePayload(response), environment)
}

export interface TradeCostRequestOptions {
  signal: AbortSignal
  timeout: number
}

export interface TradeCostApi {
  get(path: string, options: TradeCostRequestOptions): Promise<unknown>
}

export type TradeCostTimerHandle = ReturnType<typeof setTimeout>

export interface TradeCostControllerDependencies {
  api?: TradeCostApi
  read?: (
    environment: TradingEnvironment,
    path: string,
    options: TradeCostRequestOptions,
  ) => Promise<unknown>
  createAbortController?: () => AbortController
  setTimeout?: (callback: () => void, delay: number) => TradeCostTimerHandle
  clearTimeout?: (handle: TradeCostTimerHandle) => void
  timeoutMillis?: number
  onStateChange?: (state: TradeCostPanelState) => void
}

export interface TradeCostLoadOptions {
  environment: TradingEnvironment
  connected: boolean
}

export interface TradeCostPanelController {
  load(options: TradeCostLoadOptions): Promise<void>
  dispose(): void
  getState(): TradeCostPanelState
}

const initialState = (): TradeCostPanelState => ({
  report: null,
  selectedIndex: -1,
  error: '',
  loading: false,
})

export function createTradeCostPanelController(
  dependencies: TradeCostControllerDependencies,
): TradeCostPanelController {
  const {
    api,
    read,
    createAbortController = () => new AbortController(),
    setTimeout: scheduleTimer = (callback, delay) => globalThis.setTimeout(callback, delay),
    clearTimeout: cancelTimer = handle => globalThis.clearTimeout(handle),
    timeoutMillis = TRADE_COST_TIMEOUT_MILLIS,
    onStateChange,
  } = dependencies
  let state = initialState()
  let generation = 0
  let requestController: AbortController | null = null
  let timer: TradeCostTimerHandle | undefined
  let timerActive = false
  let disposed = false
  let environment: TradingEnvironment | null = null

  const publish = (next: TradeCostPanelState): void => {
    state = next
    onStateChange?.({ ...state })
  }
  const update = (patch: Partial<TradeCostPanelState>): void => {
    publish({ ...state, ...patch })
  }
  const clearRequestTimer = (): void => {
    if (timerActive && timer !== undefined) cancelTimer(timer)
    timer = undefined
    timerActive = false
  }
  const abortRequest = (): void => {
    requestController?.abort()
    requestController = null
  }

  const load = async ({ environment: target, connected }: TradeCostLoadOptions): Promise<void> => {
    clearRequestTimer()
    abortRequest()
    const current = ++generation
    const changed = environment !== null && environment !== target
    environment = target
    if (!connected || disposed) {
      publish(initialState())
      return
    }
    if (changed || (state.report !== null && state.report.environment !== target)) {
      publish(initialState())
    } else {
      update({ error: '' })
    }
    update({ loading: true })
    const activeController = createAbortController()
    requestController = activeController
    let timedOut = false
    timer = scheduleTimer(() => {
      if (current !== generation) return
      timedOut = true
      activeController.abort()
    }, timeoutMillis)
    timerActive = true
    try {
      const path = quantPath(target, 'trade-costs')
      const requestOptions = { signal: activeController.signal, timeout: timeoutMillis }
      const raw = read
        ? await read(target, path, requestOptions)
        : api
          ? await api.get(path, requestOptions)
          : null
      if (raw === null) throw Error('trade cost request dependency is missing')
      if (current !== generation || disposed) return
      if (timedOut) throw Error('timeout')
      const report = read
        ? normalizeTradeCostData(raw, target)
        : normalizeTradeCostResponse(raw, target)
      update({
        report,
        selectedIndex: report.complete ? defaultTradeCostIndex(report.items) : -1,
        error: '',
      })
    } catch {
      if (current !== generation || disposed) return
      publish({
        report: null,
        selectedIndex: -1,
        error: timedOut ? '交易成本读取超时，请重试。' : '交易成本暂未更新，请重试。',
        loading: state.loading,
      })
    } finally {
      if (current === generation) {
        clearRequestTimer()
        if (requestController === activeController) requestController = null
        if (!disposed) update({ loading: false })
      }
    }
  }

  const dispose = (): void => {
    disposed = true
    ++generation
    clearRequestTimer()
    abortRequest()
    update(initialState())
  }

  return {
    load,
    dispose,
    getState: () => ({ ...state }),
  }
}
