import type {
  EquityHistoryPanelState,
  EquityHistoryReport,
  TradingEnvironment,
} from '../types/equityHistory.ts'
import { normalizeEquityHistoryData, normalizeEquityHistoryResponse } from './equityHistory.ts'
import { quantPath } from './quantRequest.ts'

export const EQUITY_HISTORY_TIMEOUT_MILLIS = 45000
export const EQUITY_HISTORY_WINDOW_DAYS = 7

export interface EquityHistoryRequestOptions {
  signal: AbortSignal
  timeout: number
}

export interface EquityHistoryApi {
  get(path: string, options: EquityHistoryRequestOptions): Promise<unknown>
}

export interface EquityHistoryControllerDependencies {
  api?: EquityHistoryApi
  read?: (
    environment: TradingEnvironment,
    path: string,
    options: EquityHistoryRequestOptions,
  ) => Promise<unknown>
  createAbortController?: () => AbortController
  setTimeout?: (callback: () => void, delay: number) => EquityHistoryTimerHandle
  clearTimeout?: (handle: EquityHistoryTimerHandle) => void
  timeoutMillis?: number
  windowDays?: number
  now?: () => number
  onStateChange?: (state: EquityHistoryPanelState) => void
}

export interface EquityHistoryLoadOptions {
  environment: TradingEnvironment
  connected: boolean
}

export interface EquityHistoryPanelController {
  load(options: EquityHistoryLoadOptions): Promise<void>
  dispose(): void
  getState(): EquityHistoryPanelState
}

export type EquityHistoryTimerHandle = ReturnType<typeof setTimeout>

const initialState = (): EquityHistoryPanelState => ({
  report: null,
  error: '',
  loading: false,
})

export function equityHistoryWindow(
  nowMillis: number,
  windowDays = EQUITY_HISTORY_WINDOW_DAYS,
): { from: string; to: string } {
  const to = new Date(nowMillis).toISOString()
  const from = new Date(nowMillis - windowDays * 24 * 60 * 60 * 1000).toISOString()
  return { from, to }
}

export function equityHistoryPath(
  environment: TradingEnvironment,
  from: string,
  to: string,
): string {
  const base = quantPath(environment, 'equity-history')
  return `${base}?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`
}

export function createEquityHistoryPanelController(
  dependencies: EquityHistoryControllerDependencies,
): EquityHistoryPanelController {
  const {
    api,
    read,
    createAbortController = () => new AbortController(),
    setTimeout: scheduleTimer = (callback, delay) => globalThis.setTimeout(callback, delay),
    clearTimeout: cancelTimer = handle => globalThis.clearTimeout(handle),
    timeoutMillis = EQUITY_HISTORY_TIMEOUT_MILLIS,
    windowDays = EQUITY_HISTORY_WINDOW_DAYS,
    now = () => Date.now(),
    onStateChange,
  } = dependencies
  let state = initialState()
  let generation = 0
  let requestController: AbortController | null = null
  let timer: EquityHistoryTimerHandle | undefined
  let timerActive = false
  let disposed = false
  let environment: TradingEnvironment | null = null

  const publish = (next: EquityHistoryPanelState): void => {
    state = next
    onStateChange?.({ ...state })
  }
  const update = (patch: Partial<EquityHistoryPanelState>): void => {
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

  const load = async ({ environment: target, connected }: EquityHistoryLoadOptions): Promise<void> => {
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
      const window = equityHistoryWindow(now(), windowDays)
      const path = equityHistoryPath(target, window.from, window.to)
      const requestOptions = { signal: activeController.signal, timeout: timeoutMillis }
      const raw = read
        ? await read(target, path, requestOptions)
        : api
          ? await api.get(path, requestOptions)
          : null
      if (raw === null) throw Error('equity history request dependency is missing')
      if (current !== generation || disposed) return
      if (timedOut) throw Error('timeout')
      const report: EquityHistoryReport = read
        ? normalizeEquityHistoryData(raw, target)
        : normalizeEquityHistoryResponse(raw, target)
      update({ report, error: '' })
    } catch {
      if (current !== generation || disposed) return
      publish({
        report: null,
        error: timedOut ? '权益曲线读取超时，请重试。' : '权益曲线暂未更新，请重试。',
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
