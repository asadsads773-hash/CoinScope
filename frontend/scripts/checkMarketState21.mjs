import assert from 'node:assert/strict'
import http from 'node:http'
import { once } from 'node:events'
import { resolve } from 'node:path'
import { mkdir, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'
import { createProductionServer } from '../server.mjs'

const repositoryRoot = resolve(fileURLToPath(new URL('../..', import.meta.url)))
const resultDir = resolve(repositoryRoot, 'output/playwright/v12-21')
const closeAt = '2026-12-18T08:00:00Z'
const observedAt = '2026-12-18T11:53:17+00:00'
const digest = character => `sha256:${character.repeat(64)}`
const now = Date.now()

const markets = [
  { instId: 'BTC-USDT-SWAP', code: 'BTC', state: 'trend', pairing: 'btc-eth', paired: 300 },
  { instId: 'XAU-USDT-SWAP', code: 'XAU', state: 'trend', pairing: 'unsupported', paired: 0 },
  { instId: 'QQQ-USDT-SWAP', code: 'QQQ', state: 'range', pairing: 'unsupported', paired: 0 },
  { instId: 'SPY-USDT-SWAP', code: 'SPY', state: 'unknown', pairing: 'unsupported', paired: 0 },
]

function resultEnvelope(market) {
  const { instId, code, state, pairing, paired } = market
  const unknown = state === 'unknown'
  const derivedQuality = {
    candles: 'ready',
    pairedCandles: pairing === 'btc-eth' ? 'ready' : 'unsupported',
    orderFlow: code === 'QQQ' ? 'unavailable' : 'ready',
    funding: code === 'QQQ' ? 'stale' : 'ready',
    source: 'derived',
  }
  const sourceChecks = [
    { key: 'candles', status: 'ready', detail: '300 根连续已收盘 4H K 线。' },
    { key: 'pairedCandles', status: pairing === 'btc-eth' ? 'ready' : 'unsupported', detail: '配对检查。' },
    { key: 'orderFlow', status: code === 'QQQ' ? 'unavailable' : 'ready', detail: '主动成交统计。' },
    { key: 'funding', status: 'ready', detail: '资金费来源检查，不覆盖实际校验。' },
    { key: 'funding', status: 'ready', detail: '重复来源检查保留但不覆盖实际校验。' },
  ]
  return {
    jobId: `job-${code.toLowerCase()}`,
    terminalStatus: 'SUCCEEDED',
    attemptNo: 1,
    inputDigest: digest('b'),
    algorithmVersion: 'market-state-4h-v1',
    dataQuality: {
      market: instId,
      timeframe: '4H',
      closeAt,
      state,
      candleCount: 300,
      pairedCandleCount: paired,
      effectiveSamples: {
        closedCandles: 300, requiredCandles: 300, warmupCandles: 120, pairedCandles: paired, pairing,
      },
      checks: sourceChecks,
      inputDigest: digest('b'),
      algorithmVersion: 'market-state-4h-v1',
    },
    output: {
      instId,
      bar: '4H',
      observedAt,
      executionMode: 'research',
      regime: { state: unknown ? 'transition' : state, adx: unknown ? 22.5 : state === 'trend' ? 31.2 : 8.4,
        plusDi: 22.4, minusDi: 18.1, selectedStrategy: state === 'range' ? 'zscore-reversion' : state === 'trend' ? 'tsmom' : null },
      signals: [
        { id: 'adx-regime', signal: 'flat', value: unknown ? 22.5 : state === 'trend' ? 31.2 : 8.4, dataReady: true },
        { id: 'tsmom', signal: 'long', value: 0.04, dataReady: true },
        { id: 'zscore-reversion', signal: 'flat', value: 0.3, dataReady: true },
        { id: 'supertrend', signal: 'long', value: 100.1, dataReady: true },
        { id: 'squeeze', signal: 'flat', value: 0.01, dataReady: true },
      ],
      research: [],
      risk: { annualizedVolatility: 0.42, targetVolatility: 0.2, positionFactor: 0.476, maxPosition: 1 },
      marketState: {
        market: instId,
        code,
        timeframe: '4H',
        version: 'market-state-4h-v1',
        cutoff: '2026-12-18T08:00:00+00:00',
        observedAt,
        dataRange: { start: '2026-11-18T00:00:00+00:00', end: '2026-12-18T04:00:00+00:00' },
        state,
        stateSource: unknown ? 'transition' : state,
        unknown,
        evidence: {
          rawRegime: unknown ? 'transition' : state,
          adx: unknown ? 22.5 : state === 'trend' ? 31.2 : 8.4,
          plusDi: 22.4, minusDi: 18.1, adxWindow: 14, adxLower: 20, adxUpper: 25,
          selectedStrategy: state === 'range' ? 'zscore-reversion' : state === 'trend' ? 'tsmom' : null,
          momentum: 0.04, zscore: 0.3, supertrend: 'long', squeeze: 'flat',
          annualizedVolatility: 0.42, targetVolatility: 0.2, positionFactor: 0.476,
        },
        effectiveSamples: {
          closedCandles: 300, requiredCandles: 300, warmupCandles: 120, pairedCandles: paired, pairing,
        },
        dataQuality: {
          ...derivedQuality,
          checks: sourceChecks,
          provenance: { sourceChecks: Object.fromEntries(sourceChecks.map(item => [item.key, item.status])) },
        },
      },
    },
    outputDigest: digest('c'),
    errorCode: null,
    errorMessage: null,
    createdAt: new Date(now).toISOString(),
  }
}

const jobs = new Map(markets.map(market => {
  const code = market.code.toLowerCase()
  const job = {
    jobId: `job-${code}`,
    jobType: 'MARKET_STATE_4H',
    taskType: 'MARKET_STATE_4H',
    instId: market.instId,
    bar: '4H',
    market: market.instId,
    marketCode: market.code,
    timeframe: '4H',
    status: 'SUCCEEDED',
    progress: 100,
    attempt: 1,
    maxAttempts: 3,
    idempotencyKey: `scheduled:${market.instId}:4H:1766044800000:market-state-4h-v1`,
    inputDigest: digest('b'),
    algorithmVersion: 'market-state-4h-v1',
    createdAt: new Date(now - 60000).toISOString(),
    startedAt: new Date(now - 50000).toISOString(),
    finishedAt: new Date(now - 40000).toISOString(),
    cancelRequested: false,
    triggerKind: 'SCHEDULE',
    closeAt,
    dataRange: { start: '2026-11-18T00:00:00.000Z', end: '2026-12-18T04:00:00.000Z' },
    result: resultEnvelope(market),
    error: null,
    terminal: true,
  }
  return [job.jobId, job]
}))

let xauEnabled = false
const requests = []
const postedJobs = []

function settingsPayload() {
  return {
    taskType: 'MARKET_STATE_4H',
    algorithmVersion: 'market-state-4h-v1',
    bar: '4H',
    checkedAt: new Date().toISOString(),
    markets: markets.map(({ instId, code }) => ({
      instId, code, enabled: instId !== 'XAU-USDT-SWAP' || xauEnabled, updatedBy: null, updatedAt: null,
    })),
  }
}

function statusPayload() {
  const checkedAt = new Date().toISOString()
  const scheduleMarkets = markets.map(({ instId, code }) => ({
    instId, code, bar: '4H', enabled: instId !== 'XAU-USDT-SWAP' || xauEnabled,
    lastClosedAt: closeAt, lastAttemptAt: checkedAt, lastSuccessAt: closeAt,
    lastSkipAt: instId === 'XAU-USDT-SWAP' && !xauEnabled ? checkedAt : null,
    lastJobId: jobs.get(`job-${code.toLowerCase()}`)?.jobId ?? null,
    lastError: null,
    lastSkipReason: instId === 'XAU-USDT-SWAP' && !xauEnabled ? 'MARKET_DISABLED' : null,
  }))
  return {
    enabled: true, jobsEnabled: true, scheduleEnabled: true, configured: true, checkedAt,
    service: {
      available: true, service: 'coinscope-research-api', version: 'v12-20b-1', queueLength: 0,
      oldestWaitingSeconds: 0, workerHeartbeatAt: checkedAt, workerHeartbeatAgeSeconds: 2,
      workerHealthy: true, lastSuccessAt: checkedAt, workerState: 'ACTIVE', error: null,
    },
    schedule: {
      instId: 'BTC-USDT-SWAP', bar: '4H', lastClosedAt: closeAt, lastAttemptAt: checkedAt,
      lastSuccessAt: closeAt, lastJobId: 'job-btc', lastError: null, markets: scheduleMarkets,
    },
    settings: settingsPayload(),
  }
}

const fixture = http.createServer((request, response) => {
  requests.push(`${request.method} ${request.url}`)
  const parsed = new URL(request.url, 'http://localhost')
  const path = parsed.pathname
  const json = (body, status = 200) => {
    response.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
    response.end(JSON.stringify(body))
  }
  if (request.method === 'POST' && path === '/api/quant/research/jobs') {
    let raw = ''
    request.on('data', chunk => { raw += chunk })
    request.on('end', () => {
      const body = JSON.parse(raw || '{}')
      postedJobs.push(body)
      const market = markets.find(item => item.instId === body.instId) ?? markets[0]
      const jobId = `job-new-${market.code.toLowerCase()}`
      const created = {
        ...jobs.get(`job-${market.code.toLowerCase()}`),
        jobId,
        idempotencyKey: body.idempotencyKey,
        createdAt: new Date().toISOString(),
        result: { ...resultEnvelope(market), jobId },
      }
      jobs.set(jobId, created)
      json({
        jobId, status: 'SUCCEEDED', jobType: 'MARKET_STATE_4H', instId: body.instId, bar: '4H',
        idempotencyKey: body.idempotencyKey, inputDigest: digest('b'), algorithmVersion: 'market-state-4h-v1',
        createdAt: created.createdAt, reused: false, recovered: false,
      })
    })
    return
  }
  if (request.method === 'POST' && path.startsWith('/api/quant/research/market-state/settings/')) {
    const parts = path.split('/')
    const instId = parts[6]
    const action = parts[7]
    if (instId === 'XAU-USDT-SWAP') xauEnabled = action === 'enable'
    json(settingsPayload())
    return
  }
  if (path === '/api/auth/session') {
    json({
      user: { username: 'local-test', accountId: '00000000-0000-0000-0000-000000000000', canTrade: true,
        canTradeDemo: true, readOnly: false },
      csrfToken: 'test',
    })
    return
  }
  if (path === '/api/quant/research/market-state/settings') { json(settingsPayload()); return }
  if (path === '/api/quant/research/status') { json(statusPayload()); return }
  if (path === '/api/quant/research/jobs') {
    const market = parsed.searchParams.get('market')
    const from = Date.parse(parsed.searchParams.get('from') ?? '')
    const to = Date.parse(parsed.searchParams.get('to') ?? '')
    const list = [...jobs.values()].filter(job => {
      if (market && job.instId !== market) return false
      const at = Date.parse(job.closeAt)
      if (Number.isFinite(from) && at < from) return false
      if (Number.isFinite(to) && at > to) return false
      return true
    })
    json({ jobs: list, count: list.length })
    return
  }
  if (path.startsWith('/api/quant/research/jobs/')) {
    const jobId = path.split('/')[5]
    const job = jobs.get(jobId)
    if (job) { json(job); return }
    json({ detail: '研究任务不存在。' }, 404)
    return
  }
  if (path.includes('/watchlist')) { json([]); return }
  if (path.startsWith('/api/crypto/instrument-availability')) {
    json(Object.fromEntries(markets.map(({ instId }) => [instId, 'available'])))
    return
  }
  json({})
})
fixture.listen(0, '127.0.0.1')
await once(fixture, 'listening')
const fixtureTarget = `http://127.0.0.1:${fixture.address().port}`

const app = createProductionServer({
  root: process.argv[2] ? resolve(process.argv[2]) : resolve(repositoryRoot, 'frontend/dist'),
  apiTarget: fixtureTarget,
  researchTarget: fixtureTarget,
  wsTarget: fixtureTarget.replace('http:', 'ws:'),
})
app.server.listen(0, '127.0.0.1')
await once(app.server, 'listening')
const baseUrl = `http://127.0.0.1:${app.server.address().port}`

await mkdir(resultDir, { recursive: true })
const browser = await chromium.launch({
  headless: true,
  executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined,
})
const results = []

const waitFor = async (condition, label, timeout = 8000) => {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    if (await condition()) return
    await new Promise(resolve => setTimeout(resolve, 80))
  }
  throw new Error(`timed out waiting for ${label}`)
}

try {
  for (const viewport of [{ width: 1440, height: 940, name: 'desktop' }, { width: 390, height: 940, name: 'mobile' }]) {
    for (const code of ['btc', 'xau', 'qqq', 'spy']) jobs.delete(`job-new-${code}`)
    xauEnabled = false
    const context = await browser.newContext({ viewport: { width: viewport.width, height: viewport.height } })
    const page = await context.newPage()
    const errors = []
    page.on('pageerror', error => errors.push(`pageerror: ${error.message}`))
    page.on('console', message => {
      if (message.type() === 'error' && !message.text().includes('WebSocket connection')) {
        errors.push(`console: ${message.text()}`)
      }
    })

    await page.goto(`${baseUrl}/quant-research?tab=market&job=job-spy`)
    await page.locator('[data-testid="market-state-panel"]').waitFor()
    await page.locator('[data-testid="market-state-value"]').waitFor()

    assert.equal((await page.locator('[data-testid="market-state-value"]').innerText()).trim(), '未知')
    const detailText = await page.locator('[data-testid="market-state-detail"]').innerText()
    assert.match(detailText, /保持未知，不视为趋势/)
    assert.match(detailText, /指标依据/)
    assert.match(detailText, /有效样本数/)
    assert.match(detailText, /数据质量/)
    assert.match(detailText, /来源检查记录（不覆盖实际校验）/)
    assert.match(await page.locator('[data-testid="market-state-digest"]').innerText(), /^sha256:[0-9a-f]{64}$/)
    assert.match(await page.locator('[data-testid="market-state-samples"]').innerText(), /300 根已收盘 K 线/)
    assert.match(await page.locator('[data-testid="market-state-cutoff"]').innerText(), /2026/)
    assert.equal(await page.locator('[data-testid="market-state-job-job-qqq"]').count(), 1)
    const visibleJobIds = await page.locator('[data-testid^="market-state-job-"]')
      .evaluateAll(elements => elements.map(element => element.getAttribute('data-testid')))
    assert.equal(visibleJobIds.length, 4, `visible job rows: ${visibleJobIds.join(', ')}`)
    assert.equal(await page.locator('[data-testid^="market-setting-"]').count(), 4)

    await page.locator('[data-testid="market-state-job-job-qqq"]').click()
    await waitFor(async () => (await page.locator('[data-testid="market-state-value"]').innerText()).trim() === '震荡', 'range state')
    assert.match(page.url(), /job=job-qqq/)
    assert.match(await page.locator('[data-testid="market-state-detail"]').innerText(), /配对模型仅对 BTC \/ ETH 启用/)
    assert.match(await page.locator('[data-testid="market-state-detail"]').innerText(), /来源检查记录（不覆盖实际校验）/)
    assert.deepEqual(await page.locator('[data-testid="market-data-quality"]').allInnerTexts(), ['就绪', '不支持', '不可用', '过期'])
    const sourceText = await page.locator('[data-testid="market-state-detail"] details')
      .filter({ hasText: '来源检查记录（不覆盖实际校验）' }).textContent()
    assert.match(sourceText, /funding\s+ready/)

    await page.reload()
    await page.locator('[data-testid="market-state-value"]').waitFor()
    await waitFor(async () => (await page.locator('[data-testid="market-state-value"]').innerText()).trim() === '震荡', 'reopened job')
    assert.match(page.url(), /job=job-qqq/)
    assert.match(await page.locator('[data-testid="market-state-digest"]').innerText(), /^sha256:/)

    await page.selectOption('#market-state-filter-market', 'QQQ-USDT-SWAP')
    await page.fill('#market-state-filter-from', '2026-12-17T08:00')
    await page.fill('#market-state-filter-to', '2026-12-18T23:00')
    requests.length = 0
    await page.locator('[data-testid="market-state-query"]').click()
    await waitFor(() => Promise.resolve(requests.some(entry => entry.startsWith('GET /api/quant/research/jobs?'))), 'filtered list')
    const filteredRequest = requests.find(entry => entry.startsWith('GET /api/quant/research/jobs?'))
    assert.match(filteredRequest, /market=QQQ-USDT-SWAP/)
    assert.match(filteredRequest, /from=/)
    assert.match(filteredRequest, /to=/)
    await waitFor(async () => await page.locator('[data-testid^="market-state-job-"]').count() === 1, 'single filtered record')

    await page.locator('[data-testid="market-toggle-XAU"]').click()
    await waitFor(async () => (await page.locator('[data-testid="market-setting-XAU"]').innerText()).includes('已启用'), 'xau enable')
    assert.ok(requests.some(entry => entry.startsWith('POST /api/quant/research/market-state/settings/XAU-USDT-SWAP/enable')))

    await page.selectOption('#market-state-market', 'SPY-USDT-SWAP')
    await page.locator('[data-testid="market-state-submit"]').click()
    await waitFor(async () => (await page.locator('[data-testid="market-state-value"]').innerText()).trim() === '未知', 'submitted SPY state')
    assert.equal(postedJobs.at(-1)?.instId, 'SPY-USDT-SWAP')
    assert.equal(postedJobs.at(-1)?.jobType, 'MARKET_STATE_4H')
    assert.match(page.url(), /job=job-new-spy/)

    const overflow = await page.evaluate(() => {
      const panel = document.querySelector('[data-testid="market-state-panel"]')
      return panel ? panel.scrollWidth - panel.clientWidth : 0
    })
    assert.ok(overflow <= 1, `market-state panel horizontal overflow ${overflow}px`)

    const screenshot = resolve(resultDir, `market-state-${viewport.name}.png`)
    await page.screenshot({ path: screenshot, fullPage: true })
    results.push({
      viewport: viewport.name,
      width: viewport.width,
      height: viewport.height,
      errors,
      screenshot: `market-state-${viewport.name}.png`,
      checked: ['reopen-by-job-id', 'unknown-not-trend', 'range-evidence', 'derived-quality-matches-api', 'market-time-query', 'per-market-disable', 'submit-four-market-job'],
    })
    assert.deepEqual(errors, [], `${viewport.name} browser errors`)
    await context.close()
  }
  await writeFile(resolve(resultDir, 'results.json'), JSON.stringify({
    generatedAt: new Date().toISOString(),
    browserVersion: browser.version(),
    fixture: { kind: 'loopback-production-server', externalNetwork: false },
    results,
  }, null, 2) + '\n')
  console.log(JSON.stringify({ passed: true, viewports: results.length, output: resultDir }))
} finally {
  await browser.close()
  app.server.close()
  fixture.close()
}
