import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { isCompleteIncome, isIncomeEnvelope } from '../src/utils/incomeReconciliation.ts'
import {
  buildIncomeAudit,
  createIncomePanelController,
  INCOME_REQUEST_TIMEOUT_MILLIS,
  isStrategyIncome,
  normalizeIncomePanel,
  normalizeIncomePanelData,
} from '../src/utils/incomePanel.ts'

const digest = 'sha256:' + 'a'.repeat(64)
const baseline = JSON.parse(readFileSync(
  new URL('./fixtures/incomeMigrationBaseline.json', import.meta.url),
  'utf8',
))

const completeIncome = (overrides = {}) => ({
  currency: 'USDT',
  scope: 'ACCOUNT_LINEAR_SWAP_7D',
  environment: 'DEMO',
  from: '2026-12-11T07:00:00Z',
  asOf: '2026-12-18T07:00:00Z',
  asOfMillis: 1797577200000,
  complete: true,
  billCount: 2,
  incomeBillCount: 2,
  transferBillCount: 2,
  totalBillCount: 4,
  duplicateIgnoredCount: 1,
  unclassifiedBillCount: 0,
  grossRealizedPnl: 100,
  tradingFees: -2,
  fundingPnl: -3,
  netRealizedPnl: 95,
  transfers: {
    currency: 'USDT',
    transferIn: 1000,
    transferOut: -300,
    netExternalFlow: 700,
    billCount: 2,
    transferInCount: 1,
    transferOutCount: 1,
  },
  reconciliation: {
    complete: true,
    formula: 'grossRealizedPnl + tradingFees + fundingPnl = netRealizedPnl',
    balanceFormula: 'reportedBalanceChange = netRealizedPnl + netExternalFlow + unexplainedBalanceChange',
    incomeScanComplete: true,
    transferScanComplete: true,
    balanceComplete: true,
    balanceReconciled: true,
    tradeBillCount: 1,
    fundingBillCount: 1,
    transferInCount: 1,
    transferOutCount: 1,
    unclassifiedBillCount: 0,
    uniqueBillCount: 4,
    duplicateIgnoredCount: 1,
    rowBalanceDifferenceCount: 0,
    computedNetRealizedPnl: 95,
    reportedNetRealizedPnl: 95,
    difference: 0,
    netExternalFlow: 700,
    reportedBalanceChange: 795,
    unexplainedBalanceChange: 0,
    billSetDigest: digest,
  },
  calendar: Array.from({ length: 8 }, (_, index) => ({
    date: `2026-12-${String(11 + index).padStart(2, '0')}`,
    partial: index === 0 || index === 7,
    netRealizedPnl: index === 7 ? 95 : 0,
    markets: index === 7 ? [{
      instId: 'BTC-USDT-SWAP',
      billCount: 2,
      grossRealizedPnl: 100,
      tradingFees: -2,
      fundingPnl: -3,
      netRealizedPnl: 95,
    }] : [],
  })),
  message: '账户近7天USDT线性永续已实现净收益。',
  ...overrides,
})

const strategyIncome = (asOf, overrides = {}) => ({
  currency: 'USDT',
  environment: 'DEMO',
  scope: 'DEMO_STRATEGIES_7D',
  from: '2026-12-11T07:00:00Z',
  asOf,
  complete: true,
  unattributedFundingPnl: 0,
  unattributedNetRealizedPnl: 95,
  strategies: [],
  ...overrides,
})

const attribution = (asOf, environment = 'DEMO') => {
  const row = {
    key: 'manual',
    label: '人工交易',
    kind: 'MANUAL',
    instId: 'BTC-USDT-SWAP',
    direction: 'LONG',
    billCount: 1,
    grossRealizedPnl: 95,
    tradingFees: 0,
    fundingPnl: 0,
    netRealizedPnl: 95,
    attributed: true,
    sessionId: null,
    strategyVersionId: null,
    strategyName: null,
    templateId: null,
    bar: null,
    parametersDigest: null,
    frozenAt: null,
  }
  return {
    currency: 'USDT',
    scope: 'INCOME_ATTRIBUTION_7D',
    environment,
    from: new Date(Date.parse(asOf) - 7 * 24 * 60 * 60 * 1000).toISOString(),
    asOf,
    asOfMillis: Date.parse(asOf),
    complete: true,
    billCount: 1,
    tradeBillCount: 1,
    fundingBillCount: 0,
    netRealizedPnl: 95,
    grossRealizedPnl: 95,
    tradingFees: 0,
    fundingPnl: 0,
    fillCount: 1,
    fillDuplicateIgnoredCount: 0,
    fillScanComplete: true,
    fillSetDigest: null,
    billSetDigest: digest,
    accountId: 'okx-account',
    dimensions: {
      market: {
        dimension: 'MARKET',
        attributedNet: 95,
        unattributedNet: 0,
        totalNet: 95,
        difference: 0,
        reconciles: true,
        rows: [row],
      },
      direction: {
        dimension: 'DIRECTION',
        attributedNet: 95,
        unattributedNet: 0,
        totalNet: 95,
        difference: 0,
        reconciles: true,
        rows: [row],
      },
      strategy: {
        dimension: 'STRATEGY',
        attributedNet: 95,
        unattributedNet: 0,
        totalNet: 95,
        difference: 0,
        reconciles: true,
        rows: [row],
      },
    },
    items: [{
      billId: 'bill-1',
      ts: Date.parse(asOf) - 1,
      instId: 'BTC-USDT-SWAP',
      subType: '5',
      trade: true,
      funding: false,
      pnl: 95,
      fee: 0,
      net: 95,
      balanceChange: 95,
      attributionKind: 'MANUAL',
      reason: 'ORDER_NOT_OWNED_BY_STRATEGY',
      matchSource: 'BILL_ID',
      sessionId: null,
      strategyVersionId: null,
      strategyName: null,
      templateId: null,
      bar: null,
      direction: 'LONG',
      orderId: 'order-1',
      clientOrderId: null,
      fillId: null,
      price: 100,
      volume: 1,
    }],
    reasons: [],
    frozenVersions: [],
    message: '归因已核对。',
  }
}

const deferred = () => {
  let resolve
  let reject
  const promise = new Promise((resolvePromise, rejectPromise) => {
    resolve = resolvePromise
    reject = rejectPromise
  })
  return { promise, resolve, reject }
}

const flush = () => new Promise(resolve => setImmediate(resolve))

const waitForState = async (controller, predicate) => {
  for (let attempt = 0; attempt < 30; attempt++) {
    if (predicate(controller.getState())) return
    await flush()
  }
  throw Error('income controller state did not settle')
}

test('income reconciliation accepts only complete zero-difference records', () => {
  assert.equal(isIncomeEnvelope(completeIncome(), 'DEMO'), true)
  assert.equal(isIncomeEnvelope(completeIncome(), 'REAL'), false)
  assert.equal(isIncomeEnvelope(completeIncome({ currency: 'USD' }), 'DEMO'), false)
  assert.equal(isIncomeEnvelope(completeIncome({ asOfMillis: 1797567600000 }), 'DEMO'), false)
  assert.equal(isIncomeEnvelope(completeIncome({ from: '2026-12-12T07:00:00Z' }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome(), 'DEMO'), true)
  assert.equal(isCompleteIncome(completeIncome({
    reconciliation: { ...completeIncome().reconciliation, difference: 0.01 },
  }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({
    reconciliation: { ...completeIncome().reconciliation, unexplainedBalanceChange: 50, billSetDigest: null },
  }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({
    transfers: { ...completeIncome().transfers, transferOut: 300 },
  }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({ netRealizedPnl: 96 }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({
    reconciliation: { ...completeIncome().reconciliation, rowBalanceDifferenceCount: 1 },
  }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({ transferBillCount: 1 }), 'DEMO'), false)
  assert.equal(isCompleteIncome(null, 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({ calendar: 'invalid' }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({
    calendar: completeIncome().calendar.map((day, index) => (
      index === 7 ? { ...day, markets: [] } : day
    )),
  }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({
    calendar: completeIncome().calendar.slice(0, 7),
  }), 'DEMO'), false)
  assert.equal(isCompleteIncome(completeIncome({
    calendar: completeIncome().calendar.map((day, index) => (
      index === 6 ? {
        ...day,
        netRealizedPnl: 1,
        markets: [{
          instId: 'ETH-USDT-SWAP',
          billCount: 1,
          grossRealizedPnl: 1,
          tradingFees: 0,
          fundingPnl: 0,
          netRealizedPnl: 1,
        }],
      } : day
    )),
  }), 'DEMO'), false)
})

test('frozen income migration baseline preserves every normalized account amount', () => {
  const model = normalizeIncomePanel(
    { data: baseline.income.input },
    null,
    { environment: 'DEMO', compact: true },
  )
  assert.equal(model.income.complete, true)
  assert.deepEqual({
    netRealizedPnl: model.income.netRealizedPnl,
    grossRealizedPnl: model.income.grossRealizedPnl,
    tradingFees: model.income.tradingFees,
    fundingPnl: model.income.fundingPnl,
    transfers: {
      transferIn: model.income.transfers.transferIn,
      transferOut: model.income.transfers.transferOut,
      netExternalFlow: model.income.transfers.netExternalFlow,
    },
  }, baseline.income.normalized)
})

test('income panel separates transfers, exposes reconciliation and hides incomplete amounts', () => {
  const complete = completeIncome()
  const model = normalizeIncomePanel(
    { data: complete },
    { data: strategyIncome(complete.asOf) },
    { environment: 'DEMO', compact: false },
  )
  assert.equal(model.income.complete, true)
  assert.equal(model.income.transfers.transferIn, 1000)
  assert.equal(model.income.transfers.transferOut, -300)
  assert.equal(model.income.transfers.netExternalFlow, 700)
  assert.equal(model.income.reconciliation.difference, 0)
  assert.equal(model.income.reconciliation.unexplainedBalanceChange, 0)
  assert.equal(model.strategyIncome?.scope, 'DEMO_STRATEGIES_7D')

  const incomplete = completeIncome({
    complete: false,
    netRealizedPnl: 999,
    transfers: { transferIn: 1000 },
    reconciliation: {
      ...completeIncome().reconciliation,
      complete: false,
      balanceReconciled: false,
      unclassifiedBillCount: 1,
      rowBalanceDifferenceCount: 2,
      unexplainedBalanceChange: 50,
      billSetDigest: null,
    },
    message: '存在未分类账单，金额待核对。',
  })
  const hidden = normalizeIncomePanelData(
    incomplete,
    strategyIncome(incomplete.asOf),
    { environment: 'DEMO', compact: false },
  )
  assert.equal(hidden.income.complete, false)
  assert.equal(hidden.income.netRealizedPnl, undefined)
  assert.equal(hidden.income.transfers, undefined)
  assert.deepEqual(hidden.income.audit, {
    uniqueBillCount: 4,
    duplicateIgnoredCount: 1,
    unclassifiedBillCount: 1,
    rowBalanceDifferenceCount: 2,
    billSetDigest: null,
  })
  assert.equal(hidden.strategyIncome, null)
  assert.deepEqual(buildIncomeAudit(incomplete.reconciliation), hidden.income.audit)
  assert.deepEqual(buildIncomeAudit(null), null)
})

test('income responses fail closed across environment and malformed complete payloads', () => {
  const valid = completeIncome()
  assert.throws(() => normalizeIncomePanel(
    { data: valid },
    null,
    { environment: 'REAL', compact: true },
  ), /收益响应不完整/)
  assert.throws(() => normalizeIncomePanelData(
    completeIncome({
      reconciliation: { ...valid.reconciliation, unexplainedBalanceChange: 1 },
    }),
    null,
    { environment: 'DEMO', compact: true },
  ), /收益响应不完整/)

  const crossEnvironmentStrategy = strategyIncome(valid.asOf, {
    environment: 'REAL',
    scope: 'REAL_STRATEGIES_7D',
  })
  const mismatchedStrategy = normalizeIncomePanel(
    { data: valid },
    { data: crossEnvironmentStrategy },
    { environment: 'DEMO', compact: false },
  )
  assert.equal(mismatchedStrategy.income.complete, true)
  assert.equal(mismatchedStrategy.strategyIncome, null)

  assert.equal(isStrategyIncome(strategyIncome(valid.asOf), 'DEMO', valid.asOf), true)
  assert.equal(isStrategyIncome(crossEnvironmentStrategy, 'DEMO', valid.asOf), false)
  assert.equal(isStrategyIncome(strategyIncome(valid.asOf), 'DEMO', completeIncome({
    asOf: '2026-12-18T07:00:01Z',
  }).asOf), false)
  assert.equal(isStrategyIncome(strategyIncome(valid.asOf, {
    strategies: [{
      sessionId: 's1',
      instId: 'BTC-USDT-SWAP',
      templateId: 't1',
      strategyName: 'S1',
      bar: '15m',
      tradeBillCount: 1,
      grossRealizedPnl: 1,
      tradingFees: -0.1,
      reconciled: true,
      fundingPnl: null,
      netRealizedPnl: 0.9,
    }],
  }), 'DEMO', valid.asOf), false)
})

test('income controller renders the base summary before pending auxiliary requests finish', async () => {
  const base = deferred()
  const strategies = deferred()
  const attributionResult = deferred()
  const requests = []
  const client = {
    isCurrent: () => true,
    async read(path, validate, options) {
      requests.push({ path, options })
      const value = await base.promise
      assert.equal(validate(value), true)
      return value
    },
    readUnknown(path, options) {
      requests.push({ path, options })
      return path.endsWith('/strategy-income') ? strategies.promise : attributionResult.promise
    },
  }
  const controller = createIncomePanelController({
    createClient: () => client,
  })
  let completed = false
  const loading = controller.load({
    connected: true,
    environment: 'DEMO',
    compact: false,
  }).then(() => {
    completed = true
  })

  base.resolve(completeIncome())
  await waitForState(controller, state => state.income !== null)

  const rendered = controller.getState()
  assert.equal(rendered.income.complete, true)
  assert.equal(rendered.income.netRealizedPnl, 95)
  assert.equal(rendered.loading, false)
  assert.equal(rendered.error, '')
  assert.equal(rendered.strategyStatus, 'loading')
  assert.equal(rendered.attributionStatus, 'loading')
  assert.equal(completed, false)
  assert.deepEqual(requests.map(request => request.path), [
    '/quant/live/income',
    '/quant/live/strategy-income',
    '/quant/live/income-attribution',
  ])
  assert.ok(requests.every(request => request.options.timeout === INCOME_REQUEST_TIMEOUT_MILLIS))

  strategies.resolve(strategyIncome(completeIncome().asOf))
  attributionResult.resolve(attribution(completeIncome().asOf))
  await loading
  assert.equal(controller.getState().strategyStatus, 'ready')
  assert.equal(controller.getState().attributionStatus, 'ready')
  assert.equal(controller.getState().strategyIncome.complete, true)
  assert.equal(controller.getState().attribution.complete, true)
})

test('income controller isolates auxiliary failures from the base summary', async () => {
  const account = completeIncome()
  const controller = createIncomePanelController({
    createClient: () => ({
      isCurrent: () => true,
      read: async () => account,
      readUnknown(path) {
        if (path.endsWith('/strategy-income')) return Promise.reject(Error('strategy unavailable'))
        return Promise.resolve(attribution(account.asOf))
      },
    }),
  })

  await controller.load({
    connected: true,
    environment: 'DEMO',
    compact: false,
  })

  const state = controller.getState()
  assert.equal(state.income.netRealizedPnl, 95)
  assert.equal(state.error, '')
  assert.equal(state.strategyIncome, null)
  assert.equal(state.strategyStatus, 'error')
  assert.equal(state.attributionStatus, 'ready')
  assert.equal(state.attribution.netRealizedPnl, 95)
})

test('income controller rejects auxiliary responses with another cutoff or environment', async () => {
  const account = completeIncome()
  const controller = createIncomePanelController({
    createClient: () => ({
      isCurrent: () => true,
      read: async () => account,
      readUnknown(path) {
        return Promise.resolve(path.endsWith('/strategy-income')
          ? strategyIncome('2026-12-18T07:00:01Z')
          : attribution(account.asOf, 'REAL'))
      },
    }),
  })

  await controller.load({
    connected: true,
    environment: 'DEMO',
    compact: false,
  })

  const state = controller.getState()
  assert.equal(state.income.netRealizedPnl, 95)
  assert.equal(state.strategyIncome, null)
  assert.equal(state.attribution, null)
  assert.equal(state.strategyStatus, 'error')
  assert.equal(state.attributionStatus, 'error')
})

test('income controller drops an auxiliary response when the client session becomes stale', async () => {
  const strategies = deferred()
  const attributionResult = deferred()
  let current = true
  const account = completeIncome()
  const controller = createIncomePanelController({
    createClient: () => ({
      isCurrent: () => current,
      read: async () => account,
      readUnknown(path) {
        return path.endsWith('/strategy-income') ? strategies.promise : attributionResult.promise
      },
    }),
  })

  const loading = controller.load({
    connected: true,
    environment: 'DEMO',
    compact: false,
  })
  await waitForState(controller, state => state.income !== null)
  current = false
  strategies.resolve(strategyIncome(account.asOf))
  attributionResult.resolve(attribution(account.asOf))
  await loading

  const state = controller.getState()
  assert.equal(state.income, null)
  assert.equal(state.strategyIncome, null)
  assert.equal(state.attribution, null)
  assert.match(state.error, /会话已变化/)
})

test('income controller switches environment without attaching a late old response', async () => {
  const demoBase = deferred()
  const demoStrategies = deferred()
  const demoAttribution = deferred()
  const realAccount = completeIncome({ environment: 'REAL' })
  const realStrategy = strategyIncome(realAccount.asOf, {
    environment: 'REAL',
    scope: 'REAL_STRATEGIES_7D',
    strategies: [{
      sessionId: 'real-session',
      instId: 'ETH-USDT-SWAP',
      templateId: 'real-template',
      strategyName: 'REAL 当前策略',
      bar: '4H',
      tradeBillCount: 1,
      grossRealizedPnl: 100,
      tradingFees: -2,
      fundingPnl: -3,
      netRealizedPnl: 95,
      reconciled: true,
    }],
  })
  const realAttribution = attribution(realAccount.asOf, 'REAL')
  const demoRequests = []
  const demoClient = {
    isCurrent: () => true,
    async read(path, validate, options) {
      demoRequests.push({ path, options })
      const value = await demoBase.promise
      assert.equal(validate(value), true)
      return value
    },
    readUnknown(path, options) {
      demoRequests.push({ path, options })
      return path.endsWith('/strategy-income') ? demoStrategies.promise : demoAttribution.promise
    },
  }
  const realClient = {
    isCurrent: () => true,
    read: async () => realAccount,
    readUnknown(path) {
      return Promise.resolve(path.endsWith('/strategy-income') ? realStrategy : realAttribution)
    },
  }
  const controller = createIncomePanelController({
    createClient: environment => environment === 'DEMO' ? demoClient : realClient,
  })

  const demoLoading = controller.load({
    connected: true,
    environment: 'DEMO',
    compact: false,
  })
  demoBase.resolve(completeIncome())
  await waitForState(controller, state => state.income !== null)
  const pendingDemoAuxiliary = demoRequests.filter(request => !request.path.endsWith('/income'))
  assert.ok(pendingDemoAuxiliary.every(request => request.options.signal.aborted === false))

  await controller.load({
    connected: true,
    environment: 'REAL',
    compact: false,
  })
  assert.ok(pendingDemoAuxiliary.every(request => request.options.signal.aborted === true))
  assert.equal(controller.getState().income.environment, 'REAL')
  assert.equal(controller.getState().strategyIncome.strategies[0].strategyName, 'REAL 当前策略')

  demoStrategies.resolve(strategyIncome(completeIncome().asOf, {
    strategies: [{
      sessionId: 'demo-session',
      instId: 'BTC-USDT-SWAP',
      templateId: 'demo-template',
      strategyName: 'DEMO 迟到策略',
      bar: '4H',
      tradeBillCount: 1,
      grossRealizedPnl: 100,
      tradingFees: -2,
      fundingPnl: -3,
      netRealizedPnl: 95,
      reconciled: true,
    }],
  }))
  demoAttribution.resolve(attribution(completeIncome().asOf))
  await demoLoading

  const current = controller.getState()
  assert.equal(current.income.environment, 'REAL')
  assert.equal(current.strategyIncome.environment, 'REAL')
  assert.equal(current.attribution.environment, 'REAL')
  assert.equal(current.strategyIncome.strategies[0].strategyName, 'REAL 当前策略')
})

test('income controller ignores pre-logout requests after a new login', async () => {
  const oldBase = deferred()
  const oldStrategies = deferred()
  const oldAttribution = deferred()
  const oldRequests = []
  let oldCurrent = true
  const oldClient = {
    isCurrent: () => oldCurrent,
    async read(path, validate, options) {
      oldRequests.push({ path, options })
      const value = await oldBase.promise
      assert.equal(validate(value), true)
      return value
    },
    readUnknown(path, options) {
      oldRequests.push({ path, options })
      return path.endsWith('/strategy-income') ? oldStrategies.promise : oldAttribution.promise
    },
  }
  const newAccount = completeIncome()
  const newStrategy = strategyIncome(newAccount.asOf, {
    strategies: [{
      sessionId: 'new-session',
      instId: 'BTC-USDT-SWAP',
      templateId: 'new-template',
      strategyName: '重新登录后的策略',
      bar: '4H',
      tradeBillCount: 1,
      grossRealizedPnl: 100,
      tradingFees: -2,
      fundingPnl: -3,
      netRealizedPnl: 95,
      reconciled: true,
    }],
  })
  const newClient = {
    isCurrent: () => true,
    read: async () => newAccount,
    readUnknown(path) {
      return Promise.resolve(path.endsWith('/strategy-income')
        ? newStrategy
        : attribution(newAccount.asOf))
    },
  }
  let currentClient = oldClient
  const controller = createIncomePanelController({
    createClient: () => currentClient,
  })

  const oldLoading = controller.load({
    connected: true,
    environment: 'DEMO',
    compact: false,
  })
  oldCurrent = false
  await controller.load({
    connected: false,
    environment: 'DEMO',
    compact: false,
  })
  assert.deepEqual(controller.getState(), {
    income: null,
    strategyIncome: null,
    attribution: null,
    strategyStatus: 'idle',
    attributionStatus: 'idle',
    error: '',
    loading: false,
  })

  currentClient = newClient
  await controller.load({
    connected: true,
    environment: 'DEMO',
    compact: false,
  })
  oldBase.resolve(completeIncome())
  await oldLoading

  const state = controller.getState()
  assert.equal(state.income.netRealizedPnl, 95)
  assert.equal(state.strategyIncome.strategies[0].strategyName, '重新登录后的策略')
  assert.equal(state.attribution.complete, true)
  assert.equal(oldRequests[0].options.signal.aborted, true)
})

test('income panel source renders transfer, reconciliation and fail-closed audit sections', () => {
  const source = readFileSync(new URL('../src/components/QuantIncomePanel.vue', import.meta.url), 'utf8')
  const controllerSource = readFileSync(new URL('../src/utils/incomePanel.ts', import.meta.url), 'utf8')
  for (const text of ['转入转出', '转入', '转出', '净划转', '逐笔对账与流水去重',
    '未分类账单', '重复忽略', '单笔余额不平', '未解释差额', '账单指纹', '待核对账单范围']) {
    assert.match(source, new RegExp(text))
  }
  assert.match(source, /<script setup lang="ts">/)
  assert.match(source, /import type \{/)
  assert.match(source, /createIncomePanelController/)
  assert.match(source, /defineProps<Props>/)
  assert.match(source, /let timer: ReturnType<typeof setTimeout> \| undefined/)
  assert.match(source, /createQuantRequestClient/)
  assert.doesNotMatch(source, /Promise\.allSettled/)
  assert.match(controllerSource, /createLatestRequestCoordinator/)
  assert.match(controllerSource, /quantPath\(target, 'income'\)/)
  assert.match(source, /v-if="income\?\.complete" class="transfer-section"/)
  assert.match(source, /income\.reconciliation\.unexplainedBalanceChange/)
  assert.match(source, /income && !income\.complete && income\.audit/)
  assert.doesNotMatch(source, /income\?\.transfers\?[\s\S]{0,80}999/)
  assert.doesNotMatch(source, /\bvm\b|createContext|runInContext/)
})
