import type {
  IncomeAttribution,
  IncomeAudit,
  IncomeEnvelope,
  IncompleteIncomePanel,
  NormalizedIncomePanel,
  IncomePanelIncome,
  StrategyIncome,
  StrategyIncomeItem,
  TradingEnvironment,
} from '../types/income.ts'
import { normalizeIncomeAttribution } from './incomeAttribution.ts'
import { createLatestRequestCoordinator, quantPath } from './quantRequest.ts'
import { isCompleteIncome, isIncomeEnvelope } from './incomeReconciliation.ts'

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)
const isTradingEnvironment = (value: unknown): value is TradingEnvironment => (
  value === 'DEMO' || value === 'REAL'
)
const finite = (value: unknown): value is number => (
  typeof value === 'number' && Number.isFinite(value)
)
const count = (value: unknown): value is number => (
  typeof value === 'number' && Number.isInteger(value) && value >= 0
)
const digest = (value: unknown): value is string => (
  typeof value === 'string' && /^sha256:[0-9a-f]{64}$/.test(value)
)
const same = (left: number, right: number): boolean => Math.abs(left - right)
  <= Math.max(1e-9, Math.max(Math.abs(left), Math.abs(right)) * 1e-12)
const SEVEN_DAYS = 7 * 24 * 60 * 60 * 1000
export const INCOME_REQUEST_TIMEOUT_MILLIS = 45000

export type IncomeAuxiliaryStatus = 'idle' | 'loading' | 'ready' | 'error'

export interface IncomePanelState {
  income: IncomePanelIncome | null
  strategyIncome: StrategyIncome | null
  attribution: IncomeAttribution | null
  strategyStatus: IncomeAuxiliaryStatus
  attributionStatus: IncomeAuxiliaryStatus
  error: string
  loading: boolean
}

export interface IncomeRequestOptions {
  signal: AbortSignal
  timeout: number
}

export interface IncomeRequestClient {
  isCurrent(): boolean
  readUnknown(path: string, options?: IncomeRequestOptions): Promise<unknown>
  read<T>(
    path: string,
    validate: (value: unknown) => value is T,
    options?: IncomeRequestOptions,
  ): Promise<T>
}

export interface IncomePanelControllerDependencies {
  createClient: (environment: TradingEnvironment) => IncomeRequestClient | null
  timeoutMillis?: number
  onStateChange?: (state: IncomePanelState) => void
}

export interface IncomePanelLoadOptions {
  connected: boolean
  environment: TradingEnvironment
  compact: boolean
}

export interface IncomePanelController {
  load(options: IncomePanelLoadOptions): Promise<void>
  reset(): void
  dispose(): void
  getState(): IncomePanelState
}

const initialState = (): IncomePanelState => ({
  income: null,
  strategyIncome: null,
  attribution: null,
  strategyStatus: 'idle',
  attributionStatus: 'idle',
  error: '',
  loading: false,
})

function responsePayload(response: unknown): unknown {
  return isRecord(response) ? response.data : undefined
}

export function buildIncomeAudit(reconciliation: unknown): IncomeAudit | null {
  if (!isRecord(reconciliation)) return null
  const safeCount = (value: unknown): number | null => count(value) ? value : null
  const billSetDigest = reconciliation.billSetDigest
  return {
    uniqueBillCount: safeCount(reconciliation.uniqueBillCount),
    duplicateIgnoredCount: safeCount(reconciliation.duplicateIgnoredCount),
    unclassifiedBillCount: safeCount(reconciliation.unclassifiedBillCount),
    rowBalanceDifferenceCount: safeCount(reconciliation.rowBalanceDifferenceCount),
    billSetDigest: digest(billSetDigest) ? billSetDigest : null,
  }
}

function validStrategyIncomeItem(value: unknown): value is StrategyIncomeItem {
  if (!isRecord(value)
    || typeof value.sessionId !== 'string'
    || typeof value.instId !== 'string'
    || typeof value.templateId !== 'string'
    || typeof value.strategyName !== 'string'
    || typeof value.bar !== 'string'
    || !count(value.tradeBillCount)
    || !finite(value.grossRealizedPnl)
    || !finite(value.tradingFees)
    || typeof value.reconciled !== 'boolean') return false
  if (value.reconciled) {
    if (!finite(value.fundingPnl) || !finite(value.netRealizedPnl)) return false
    return same(
      value.grossRealizedPnl + value.tradingFees + value.fundingPnl,
      value.netRealizedPnl,
    )
  }
  return value.fundingPnl === null && value.netRealizedPnl === null
}

export function isStrategyIncome(
  data: unknown,
  environment: TradingEnvironment,
  asOf?: string,
): data is StrategyIncome {
  if (!isRecord(data)
    || !isTradingEnvironment(environment)
    || data.currency !== 'USDT'
    || data.environment !== environment
    || data.scope !== `${environment}_STRATEGIES_7D`
    || typeof data.from !== 'string'
    || typeof data.asOf !== 'string'
    || typeof data.complete !== 'boolean'
    || !finite(data.unattributedFundingPnl)
    || (data.unattributedNetRealizedPnl !== null && !finite(data.unattributedNetRealizedPnl))
    || !Array.isArray(data.strategies)
    || !data.strategies.every(validStrategyIncomeItem)) return false
  const from = Date.parse(data.from)
  const reportAsOf = Date.parse(data.asOf)
  if (!Number.isFinite(from)
    || !Number.isFinite(reportAsOf)
    || from !== reportAsOf - SEVEN_DAYS
    || (asOf !== undefined && data.asOf !== asOf)) return false
  return !data.complete || finite(data.unattributedNetRealizedPnl)
}

export function normalizeStrategyIncome(
  data: unknown,
  environment: TradingEnvironment,
  asOf: string,
): StrategyIncome | null {
  if (!isStrategyIncome(data, environment, asOf) || !data.complete) return null
  return data
}

function normalizeIncompleteIncome(data: IncomeEnvelope): IncompleteIncomePanel {
  return {
    complete: false,
    asOf: data.asOf,
    message: typeof data.message === 'string' && data.message
      ? data.message
      : '账单未读完，金额待核对。',
    audit: buildIncomeAudit(data.reconciliation),
  }
}

export function normalizeIncomePanelData(
  accountIncome: unknown,
  strategyIncome: unknown,
  options: { environment: TradingEnvironment; compact: boolean; attribution?: unknown },
): NormalizedIncomePanel {
  const { environment, compact } = options
  if (!isIncomeEnvelope(accountIncome, environment)) throw Error('收益响应不完整')
  if (accountIncome.complete) {
    if (!isCompleteIncome(accountIncome, environment)) throw Error('收益响应不完整')
    const strategies = compact
      ? null
      : normalizeStrategyIncome(strategyIncome, environment, accountIncome.asOf)
    const attribution = compact
      ? null
      : normalizeIncomeAttribution(options.attribution, environment, accountIncome.asOf)
    return {
      income: accountIncome,
      strategyIncome: strategies,
      attribution,
    }
  }
  return {
    income: normalizeIncompleteIncome(accountIncome),
    strategyIncome: null,
    attribution: null,
  }
}

export function normalizeIncomePanel(
  accountResponse: unknown,
  strategyResponse: unknown,
  options: { environment: TradingEnvironment; compact: boolean },
  attributionResponse?: unknown,
): NormalizedIncomePanel {
  return normalizeIncomePanelData(
    responsePayload(accountResponse),
    strategyResponse === null ? null : responsePayload(strategyResponse),
    {
      ...options,
      attribution: attributionResponse === null || attributionResponse === undefined
        ? null
        : responsePayload(attributionResponse),
    },
  )
}

export function createIncomePanelController(
  dependencies: IncomePanelControllerDependencies,
): IncomePanelController {
  const {
    createClient,
    timeoutMillis = INCOME_REQUEST_TIMEOUT_MILLIS,
    onStateChange,
  } = dependencies
  const requests = createLatestRequestCoordinator()
  let state = initialState()
  let environment: TradingEnvironment | null = null
  let disposed = false

  const publish = (next: IncomePanelState): void => {
    state = next
    onStateChange?.({ ...state })
  }
  const update = (patch: Partial<IncomePanelState>): void => {
    publish({ ...state, ...patch })
  }
  const baseIsCurrent = (
    accountIncome: NormalizedIncomePanel['income'],
  ): boolean => (
    state.income === accountIncome
    && accountIncome.complete
    && typeof accountIncome.asOf === 'string'
  )
  const requestIsCurrent = (
    client: IncomeRequestClient,
    ticket: ReturnType<typeof requests.begin>,
    accountIncome: NormalizedIncomePanel['income'],
  ): boolean => {
    if (disposed || !requests.isCurrent(ticket)) return false
    if (!client.isCurrent()) {
      requests.cancel()
      publish({ ...initialState(), error: '当前会话已变化，请重新进入收益页。' })
      return false
    }
    return baseIsCurrent(accountIncome)
  }

  async function loadStrategyIncome(
    client: IncomeRequestClient,
    ticket: ReturnType<typeof requests.begin>,
    target: TradingEnvironment,
    accountIncome: Extract<IncomePanelIncome, { complete: true }>,
    options: IncomeRequestOptions,
  ): Promise<void> {
    try {
      const raw = await client.readUnknown(quantPath(target, 'strategy-income'), options)
      if (!requestIsCurrent(client, ticket, accountIncome)) return
      const normalized = normalizeStrategyIncome(raw, target, accountIncome.asOf)
      update(normalized
        ? { strategyIncome: normalized, strategyStatus: 'ready' }
        : { strategyIncome: null, strategyStatus: 'error' })
    } catch {
      if (!requestIsCurrent(client, ticket, accountIncome)) return
      update({ strategyIncome: null, strategyStatus: 'error' })
    }
  }

  async function loadAttribution(
    client: IncomeRequestClient,
    ticket: ReturnType<typeof requests.begin>,
    target: TradingEnvironment,
    accountIncome: Extract<IncomePanelIncome, { complete: true }>,
    options: IncomeRequestOptions,
  ): Promise<void> {
    try {
      const raw = await client.readUnknown(quantPath(target, 'income-attribution'), options)
      if (!requestIsCurrent(client, ticket, accountIncome)) return
      const normalized = normalizeIncomeAttribution(raw, target, accountIncome.asOf)
      update(normalized
        ? { attribution: normalized, attributionStatus: 'ready' }
        : { attribution: null, attributionStatus: 'error' })
    } catch {
      if (!requestIsCurrent(client, ticket, accountIncome)) return
      update({ attribution: null, attributionStatus: 'error' })
    }
  }

  const reset = (): void => {
    requests.cancel()
    environment = null
    publish(initialState())
  }

  const load = async ({ connected, environment: target, compact }: IncomePanelLoadOptions): Promise<void> => {
    if (disposed) return
    if (!connected) {
      reset()
      return
    }
    const changedEnvironment = environment !== null && environment !== target
    environment = target
    if (changedEnvironment) publish(initialState())
    else update({ error: '' })
    const ticket = requests.begin()
    const client = createClient(target)
    if (!client) {
      publish({ ...initialState(), error: '当前会话无权读取该账户收益。' })
      requests.finish(ticket)
      return
    }
    update({ loading: true })
    const options: IncomeRequestOptions = {
      signal: ticket.controller.signal,
      timeout: timeoutMillis,
    }
    try {
      const account = await client.read(
        quantPath(target, 'income'),
        value => isIncomeEnvelope(value, target),
        options,
      )
      if (!requests.isCurrent(ticket) || disposed) return
      if (!client.isCurrent()) {
        publish({ ...initialState(), error: '当前会话已变化，请重新进入收益页。' })
        return
      }
      const normalized = normalizeIncomePanelData(account, null, {
        environment: target,
        compact: true,
      })
      const accountIncome = normalized.income
      const loadAuxiliary = !compact && accountIncome.complete
      update({
        income: accountIncome,
        strategyIncome: null,
        attribution: null,
        strategyStatus: loadAuxiliary ? 'loading' : 'idle',
        attributionStatus: loadAuxiliary ? 'loading' : 'idle',
        error: '',
        loading: false,
      })
      if (loadAuxiliary) {
        await Promise.allSettled([
          loadStrategyIncome(client, ticket, target, accountIncome, options),
          loadAttribution(client, ticket, target, accountIncome, options),
        ])
      }
    } catch {
      if (!requests.isCurrent(ticket) || disposed) return
      if (!client.isCurrent()) {
        publish({ ...initialState(), error: '当前会话已变化，请重新进入收益页。' })
        return
      }
      publish({ ...initialState(), error: '实际收益暂未更新，请重试。' })
    } finally {
      if (requests.isCurrent(ticket)) requests.finish(ticket)
    }
  }

  const dispose = (): void => {
    if (disposed) return
    disposed = true
    requests.cancel()
    environment = null
    publish(initialState())
  }

  return {
    load,
    reset,
    dispose,
    getState: () => ({ ...state }),
  }
}
