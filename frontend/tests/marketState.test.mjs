import assert from 'node:assert/strict'
import test from 'node:test'
import {
  marketSetting,
  marketStateLabel,
  marketStateQuery,
  normalizeMarketStateOutcome,
  safeMarketStateOutcome,
} from '../src/utils/marketState.ts'
import {
  normalizeResearchJob,
  normalizeResearchJobStatusResponse,
  normalizeResearchMarketSettings,
} from '../src/utils/researchJobs.ts'
import { createResearchJobsController } from '../src/utils/researchJobsPanel.ts'

const NOW = '2026-12-18T12:00:00.000Z'
const DIGEST = `sha256:${'b'.repeat(64)}`
const KEY = 'web-market-0001'

const summary = (overrides = {}) => ({
  market: 'QQQ-USDT-SWAP',
  code: 'QQQ',
  timeframe: '4H',
  version: 'market-state-4h-v1',
  cutoff: '2026-12-18T08:00:00+00:00',
  observedAt: '2026-12-18T11:53:17+00:00',
  dataRange: { start: '2026-11-18T00:00:00+00:00', end: '2026-12-18T04:00:00+00:00' },
  state: 'range',
  stateSource: 'range',
  unknown: false,
  evidence: {
    adx: 7.33, plusDi: 18.4, minusDi: 19.1, adxWindow: 14, adxLower: 20, adxUpper: 25,
    selectedStrategy: 'zscore-reversion', momentum: -0.02, zscore: 0.4, supertrend: 'short',
    squeeze: 'flat', annualizedVolatility: 0.5, targetVolatility: 0.2, positionFactor: 0.4,
  },
  effectiveSamples: { closedCandles: 300, requiredCandles: 300, warmupCandles: 120, pairedCandles: 0, pairing: 'unsupported' },
  dataQuality: {
    candles: 'ready', pairedCandles: 'unsupported', orderFlow: 'ready', funding: 'ready',
    source: 'derived',
    checks: [{ key: 'candles', status: 'ready', detail: '300 根连续已收盘 4H K 线。' }],
  },
  ...overrides,
})

const resultEnvelope = (state = 'range') => ({
  terminalStatus: 'SUCCEEDED',
  inputDigest: DIGEST,
  algorithmVersion: 'research-v12.20A.1',
  dataQuality: { market: 'QQQ-USDT-SWAP', candleCount: 300, state },
  output: {
    instId: 'QQQ-USDT-SWAP', bar: '4H', executionMode: 'research',
    marketState: summary({ state, stateSource: state === 'unknown' ? 'transition' : state, unknown: state === 'unknown' }),
  },
})

const job = (overrides = {}) => ({
  jobId: 'job-qqq-1',
  jobType: 'MARKET_STATE_4H',
  instId: 'QQQ-USDT-SWAP',
  bar: '4H',
  market: 'QQQ-USDT-SWAP',
  marketCode: 'QQQ',
  status: 'SUCCEEDED',
  progress: 100,
  attempt: 1,
  maxAttempts: 3,
  idempotencyKey: 'scheduled:QQQ-USDT-SWAP:4H:1766044800000:market-state-4h-v1',
  inputDigest: DIGEST,
  algorithmVersion: 'market-state-4h-v1',
  createdAt: NOW,
  startedAt: NOW,
  finishedAt: NOW,
  cancelRequested: false,
  triggerKind: 'SCHEDULE',
  closeAt: '2026-12-18T08:00:00Z',
  dataRange: { start: '2026-11-18T00:00:00.000Z', end: '2026-12-18T04:00:00.000Z' },
  result: resultEnvelope(),
  error: null,
  terminal: true,
  ...overrides,
})

const memoryStorage = () => {
  const map = new Map()
  return {
    getItem: key => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => map.set(key, String(value)),
    removeItem: key => map.delete(key),
  }
}

const controllerHarness = handler => {
  const calls = []
  const subscriptions = []
  const controller = createResearchJobsController({
    request: async (method, path, body, options) => {
      calls.push({ method, path, body, options })
      return handler(method, path, body, options)
    },
    scope: () => ({ username: 'operator', accountId: 'acct-operator' }),
    storage: memoryStorage(),
    randomKey: () => KEY,
    subscribe: options => {
      subscriptions.push(options)
      return () => {}
    },
  })
  return { controller, calls, subscriptions }
}

test('market-state outcome keeps state and evidence without ever coercing unknown to trend', () => {
  const range = normalizeMarketStateOutcome(resultEnvelope('range'))
  assert.equal(range.state, 'range')
  assert.equal(range.unknown, false)
  assert.equal(range.effectiveSamples.closedCandles, 300)
  assert.equal(range.evidence.adx, 7.33)
  assert.equal(range.inputDigest, DIGEST)
  assert.equal(range.resultDataQuality.candleCount, 300)
  assert.equal(range.dataQualityStatus.funding, 'ready')
  assert.equal(marketStateLabel(range.state), '震荡')

  const unknown = normalizeMarketStateOutcome(resultEnvelope('unknown'))
  assert.equal(unknown.state, 'unknown')
  assert.equal(unknown.unknown, true)
  assert.equal(marketStateLabel(unknown.state), '未知')
  assert.notEqual(unknown.state, 'trend')

  const transition = normalizeMarketStateOutcome({
    ...resultEnvelope(),
    output: { ...resultEnvelope().output, marketState: summary({ state: 'transition' }) },
  })
  assert.equal(transition.state, 'unknown')
  assert.equal(transition.unknown, true)

  const missingState = normalizeMarketStateOutcome({
    ...resultEnvelope(),
    output: { ...resultEnvelope().output, marketState: summary({ state: undefined }) },
  })
  assert.equal(missingState.state, 'unknown')

  assert.throws(() => normalizeMarketStateOutcome(resultEnvelope('surprise')), /不会默认填充为趋势/)
  const brokenSamples = resultEnvelope()
  brokenSamples.output.marketState.effectiveSamples.closedCandles = -1
  assert.throws(() => normalizeMarketStateOutcome(brokenSamples), /effectiveSamples/)
  assert.equal(safeMarketStateOutcome({ not: 'a result' }), null)
  assert.equal(safeMarketStateOutcome(resultEnvelope('surprise')), null)
})

test('final data quality is derived from actual research and never copied from source checks', () => {
  const derived = summary({
    dataQuality: {
      candles: 'ready', pairedCandles: 'unsupported', orderFlow: 'unavailable', funding: 'stale',
      source: 'derived',
      checks: [
        { key: 'funding', status: 'ready', detail: '上游报告就绪' },
        { key: 'funding', status: 'ready', detail: '重复就绪' },
        { key: 'orderFlow', status: 'ready', detail: '上游报告就绪' },
      ],
    },
  })
  const outcome = normalizeMarketStateOutcome(resultEnvelope('range'))
  const withDerived = normalizeMarketStateOutcome({
    ...resultEnvelope('range'),
    output: { ...resultEnvelope('range').output, marketState: derived },
  })
  assert.equal(outcome.dataQualityStatus.orderFlow, 'ready')
  assert.equal(withDerived.dataQualityStatus.orderFlow, 'unavailable')
  assert.equal(withDerived.dataQualityStatus.funding, 'stale')
  assert.equal(withDerived.dataQuality.checks.length, 3)

  const contradictory = summary({
    dataQuality: { ...derived, candles: 'ready', orderFlow: 'ready', funding: 'ready' },
  })
  assert.throws(() => normalizeMarketStateOutcome({
    ...resultEnvelope(),
    output: { ...resultEnvelope().output, marketState: {
      ...contradictory, dataQuality: { ...contradictory.dataQuality, funding: 'contradiction' },
    } },
  }), /数据质量字段 funding 无效/)

  const unsupported = summary({
    dataQuality: {
      candles: 'ready', pairedCandles: 'unsupported', orderFlow: 'unavailable', funding: 'unavailable',
      source: 'derived', checks: [],
    },
  })
  const unknownOutcome = normalizeMarketStateOutcome({
    ...resultEnvelope(),
    output: { ...resultEnvelope().output, marketState: unsupported },
  })
  assert.equal(unknownOutcome.dataQualityStatus.funding, 'unavailable')
  assert.equal(marketStateLabel(unknownOutcome.state), '震荡')
})

test('market settings cover all four markets and must reject partial payloads', () => {
  const payload = {
    taskType: 'MARKET_STATE_4H',
    algorithmVersion: 'market-state-4h-v1',
    bar: '4H',
    checkedAt: NOW,
    markets: [
      { instId: 'BTC-USDT-SWAP', code: 'BTC', enabled: true, updatedBy: null, updatedAt: null },
      { instId: 'XAU-USDT-SWAP', code: 'XAU', enabled: false, updatedBy: 'operator', updatedAt: NOW },
      { instId: 'QQQ-USDT-SWAP', code: 'QQQ', enabled: true, updatedBy: null, updatedAt: null },
      { instId: 'SPY-USDT-SWAP', code: 'SPY', enabled: true, updatedBy: null, updatedAt: null },
    ],
  }
  const settings = normalizeResearchMarketSettings(payload)
  assert.equal(settings.markets.length, 4)
  assert.equal(marketSetting(settings, 'XAU-USDT-SWAP'), false)
  assert.equal(marketSetting(settings, 'SPY-USDT-SWAP'), true)
  assert.equal(marketSetting(null, 'BTC-USDT-SWAP'), false)
  assert.throws(() => normalizeResearchMarketSettings({ ...payload, markets: payload.markets.slice(0, 3) }), /完整覆盖/)
  assert.throws(() => normalizeResearchMarketSettings({
    ...payload, markets: [...payload.markets.slice(0, 3), { ...payload.markets[3], enabled: 'yes' }],
  }), /启用状态/)
})

test('market filter query and status response include four schedules and scheduler summary', () => {
  assert.equal(
    marketStateQuery({ market: 'XAU-USDT-SWAP', from: '2026-12-17T00:00:00.000Z', to: '2026-12-18T12:00:00.000Z' }),
    'market=XAU-USDT-SWAP&from=2026-12-17T00%3A00%3A00.000Z&to=2026-12-18T12%3A00%3A00.000Z',
  )
  const status = normalizeResearchJobStatusResponse({
    enabled: true, jobsEnabled: true, scheduleEnabled: true, configured: true, checkedAt: NOW,
    service: {
      available: true, service: 'coinscope-research-api', version: 'v12-20b-1', queueLength: 0,
      oldestWaitingSeconds: 0, workerHeartbeatAt: NOW, workerHeartbeatAgeSeconds: 1,
      workerHealthy: true, lastSuccessAt: NOW, error: null,
    },
    schedule: {
      instId: 'BTC-USDT-SWAP', bar: '4H', lastClosedAt: NOW, lastAttemptAt: NOW,
      lastSuccessAt: NOW, lastJobId: 'job-btc', lastError: null,
      markets: ['BTC-USDT-SWAP', 'XAU-USDT-SWAP', 'QQQ-USDT-SWAP', 'SPY-USDT-SWAP'].map((instId, index) => ({
        instId, code: instId.split('-')[0], bar: '4H', enabled: index !== 1,
        lastClosedAt: NOW, lastAttemptAt: NOW, lastSuccessAt: index === 1 ? null : NOW,
        lastSkipAt: index === 1 ? NOW : null, lastJobId: index === 1 ? null : `job-${index}`,
        lastError: null, lastSkipReason: index === 1 ? 'MARKET_DISABLED' : null,
      })),
    },
  })
  assert.equal(status.schedule.markets.length, 4)
  assert.equal(status.schedule.markets[1].enabled, false)
  assert.equal(status.schedule.markets[1].lastSkipReason, 'MARKET_DISABLED')
  assert.equal(status.schedule.markets[2].instId, 'QQQ-USDT-SWAP')
})

test('controller submits the chosen market and queries records by market and close time', async () => {
  const { controller, calls, subscriptions } = controllerHarness((method, path) => {
    if (method === 'POST' && path === '/quant/research/jobs') {
      return {
        status: 202,
        data: {
          jobId: 'job-xau-1', status: 'QUEUED', jobType: 'MARKET_STATE_4H', instId: 'XAU-USDT-SWAP', bar: '4H',
          idempotencyKey: KEY, inputDigest: DIGEST, algorithmVersion: 'market-state-4h-v1', createdAt: NOW,
          reused: false, recovered: false,
        },
      }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-xau-1') {
      return {
        status: 200,
        data: job({
          jobId: 'job-xau-1', instId: 'XAU-USDT-SWAP', market: 'XAU-USDT-SWAP', marketCode: 'XAU',
          status: 'RUNNING', progress: 20, finishedAt: null, result: null, terminal: false,
        }),
      }
    }
    if (method === 'GET' && path.startsWith('/quant/research/jobs?')) {
      return { status: 200, data: { jobs: [job()], count: 1 } }
    }
    return { status: 404, data: {} }
  })

  await controller.submit({ instId: 'XAU-USDT-SWAP' })
  const post = calls.find(call => call.method === 'POST')
  assert.equal(post.body.jobType, 'MARKET_STATE_4H')
  assert.equal(post.body.instId, 'XAU-USDT-SWAP')
  assert.equal(post.body.bar, '4H')
  assert.deepEqual(post.body.parameters, {market:'XAU-USDT-SWAP', timeframe:'4H', candleCount:300})
  assert.equal(post.options.headers['Idempotency-Key'], KEY)
  assert.equal(controller.getState().selected.jobId, 'job-xau-1')
  assert.equal(controller.getState().selected.status, 'RUNNING')
  assert.equal(subscriptions.at(-1).jobId, 'job-xau-1')

  await controller.refreshList({
    market: 'QQQ-USDT-SWAP',
    from: '2026-12-17T00:00:00.000Z',
    to: '2026-12-18T12:00:00.000Z',
  })
  const listCall = calls.filter(call => call.method === 'GET' && call.path.startsWith('/quant/research/jobs?'))
    .at(-1)
  const query = new URLSearchParams(listCall.path.split('?')[1])
  assert.equal(query.get('market'), 'QQQ-USDT-SWAP')
  assert.equal(query.get('from'), '2026-12-17T00:00:00.000Z')
  assert.equal(query.get('to'), '2026-12-18T12:00:00.000Z')
  controller.dispose()
})

test('reopening a persisted record returns normalized state evidence and digest', async () => {
  const { controller } = controllerHarness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs/job-qqq-1') return { status: 200, data: job() }
    return { status: 404, data: {} }
  })
  await controller.select('job-qqq-1')
  const selected = controller.getState().selected
  assert.equal(selected.market, 'QQQ-USDT-SWAP')
  assert.equal(selected.closeAt, '2026-12-18T08:00:00Z')
  assert.equal(selected.triggerKind, 'SCHEDULE')
  const outcome = normalizeMarketStateOutcome(selected.result)
  assert.equal(outcome.state, 'range')
  assert.equal(outcome.cutoff, '2026-12-18T08:00:00+00:00')
  assert.equal(outcome.inputDigest, DIGEST)
  assert.equal(normalizeResearchJob(job()).terminal, true)
  controller.dispose()
})

test('normalizer rejects success results without a digest but accepts queued jobs without one', () => {
  assert.throws(() => normalizeResearchJob(job({ inputDigest: '' })), /inputDigest/)
  const queued = normalizeResearchJob(job({
    status: 'QUEUED', progress: 0, finishedAt: null, result: null, terminal: false,
    error: null,
  }))
  assert.equal(queued.status, 'QUEUED')
  assert.equal(queued.result, null)
})
