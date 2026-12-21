import type {
  CapitalEfficiencyPanelState,
  CapitalEfficiencyReport,
  TradingEnvironment,
} from '../types/capitalEfficiency.ts'
import { normalizeCapitalEfficiencyData, normalizeCapitalEfficiencyResponse } from './capitalEfficiency.ts'
import { quantPath } from './quantRequest.ts'

export const CAPITAL_EFFICIENCY_TIMEOUT_MILLIS = 30000

export interface CapitalEfficiencyRequestOptions {
  signal: AbortSignal
  timeout: number
}

export interface CapitalEfficiencyControllerDependencies {
  read?: (
    environment: TradingEnvironment,
    path: string,
    options: CapitalEfficiencyRequestOptions,
  ) => Promise<unknown>
  createAbortController?: () => AbortController
  setTimeout?: (callback: () => void, delay: number) => ReturnType<typeof setTimeout>
  clearTimeout?: (handle: ReturnType<typeof setTimeout>) => void
  timeoutMillis?: number
  onStateChange?: (state: CapitalEfficiencyPanelState) => void
}

export interface CapitalEfficiencyLoadOptions {
  environment: TradingEnvironment
  connected: boolean
}

export interface CapitalEfficiencyPanelController {
  load(options: CapitalEfficiencyLoadOptions): Promise<void>
  dispose(): void
  getState(): CapitalEfficiencyPanelState
}

export function capitalEfficiencyPath(environment: TradingEnvironment): string {
  return quantPath(environment, 'capital-efficiency')
}

const initialState = (): CapitalEfficiencyPanelState => ({
  report: null,
  error: '',
  loading: false,
})

export function createCapitalEfficiencyPanelController(
  dependencies: CapitalEfficiencyControllerDependencies,
): CapitalEfficiencyPanelController {
  const {
    read,
    createAbortController = () => new AbortController(),
    setTimeout: scheduleTimer = (callback, delay) => globalThis.setTimeout(callback, delay),
    clearTimeout: cancelTimer = handle => globalThis.clearTimeout(handle),
    timeoutMillis = CAPITAL_EFFICIENCY_TIMEOUT_MILLIS,
    onStateChange,
  } = dependencies
  let state = initialState()
  let generation = 0
  let requestController: AbortController | null = null
  let timer: ReturnType<typeof setTimeout> | undefined
  let timerActive = false
  let disposed = false
  let environment: TradingEnvironment | null = null

  const publish = (next: CapitalEfficiencyPanelState): void => {
    state = next
    onStateChange?.({ ...state })
  }
  const update = (patch: Partial<CapitalEfficiencyPanelState>): void => {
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

  const load = async ({ environment: target, connected }: CapitalEfficiencyLoadOptions): Promise<void> => {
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
      if (!read) throw Error('capital efficiency request dependency is missing')
      const raw = await read(target, capitalEfficiencyPath(target), {
        signal: activeController.signal,
        timeout: timeoutMillis,
      })
      if (current !== generation || disposed) return
      if (timedOut) throw Error('timeout')
      const report: CapitalEfficiencyReport = normalizeCapitalEfficiencyData(raw, target)
      update({ report, error: '' })
    } catch {
      if (current !== generation || disposed) return
      publish({
        report: null,
        error: timedOut ? '资本使用效率读取超时，请重试。' : '资本使用效率暂未更新，请重试。',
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

export function normalizeCapitalEfficiencyPayload(
  response: unknown,
  environment: TradingEnvironment,
): CapitalEfficiencyReport {
  return normalizeCapitalEfficiencyResponse(response, environment)
}
