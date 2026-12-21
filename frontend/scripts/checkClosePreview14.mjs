import assert from 'node:assert/strict'
import { once } from 'node:events'
import { mkdir, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'
import { createProductionServer } from '../server.mjs'

const repositoryRoot = resolve(fileURLToPath(new URL('../..', import.meta.url)))
const resultDir = resolve(repositoryRoot, 'output/playwright/v12-14')
const accountId = '1a027754-7359-4d35-8dd4-c33579c6e501'
const sessionId = '11111111-1111-4111-8111-111111111111'
const secondSessionId = '22222222-2222-4222-8222-222222222222'
const now = Date.now()

const app = createProductionServer({
  root: process.argv[2] ? resolve(process.argv[2]) : resolve(repositoryRoot, 'frontend/dist'),
  apiTarget: 'http://127.0.0.1:9',
  researchTarget: 'http://127.0.0.1:9',
  wsTarget: 'ws://127.0.0.1:9',
})
app.server.listen(0, '127.0.0.1')
await once(app.server, 'listening')
const baseUrl = `http://127.0.0.1:${app.server.address().port}`

function statePayload(environment) {
  return {
    sessions: [{
      sessionId, templateId: 'double-ma', strategyName: '双均线', instId: 'BTC-USDT-SWAP', bar: '15m',
      status: 'RUNNING', message: '运行中', createdAt: new Date(now - 60000).toISOString(),
      updatedAt: new Date(now).toISOString(), orders: [], stops: [], positionUnits: 1,
      reconciliation: { status: 'MATCHED', actualNetContracts: 1, managedNetContracts: 1, differenceContracts: 0,
        sessionManagedNetContracts: 1, checkedAt: new Date(now).toISOString(), canConfirmFlat: false },
    }, {
      sessionId: secondSessionId, templateId: 'double-ma', strategyName: '双均线', instId: 'ETH-USDT-SWAP', bar: '15m',
      status: 'RUNNING', message: '运行中', createdAt: new Date(now - 50000).toISOString(),
      updatedAt: new Date(now).toISOString(), orders: [], stops: [], positionUnits: 1,
      reconciliation: { status: 'MATCHED', actualNetContracts: 1, managedNetContracts: 1, differenceContracts: 0,
        sessionManagedNetContracts: 1, checkedAt: new Date(now).toISOString(), canConfirmFlat: false },
    }],
    connection: { configured: true, connected: true, environment, posMode: 'net_mode', acctLv: '2', tradePermission: true },
    exchange: { account: { equity: 1000, available: 900 }, positions: [{ instId: 'BTC-USDT-SWAP', marginMode: 'isolated', volume: 1 }],
      orders: [], trades: [] },
    instruments: [{ instId: 'BTC-USDT-SWAP', minSz: '1', lotSz: '1', tickSz: '0.1', state: 'live', settleCcy: 'USDT',
      ctType: 'linear', ctVal: '0.01', ctValCcy: 'BTC' }, { instId: 'ETH-USDT-SWAP', minSz: '1', lotSz: '1',
      tickSz: '0.1', state: 'live', settleCcy: 'USDT', ctType: 'linear', ctVal: '0.1', ctValCcy: 'ETH' }],
    pollSeconds: 30, at: new Date(now).toISOString(),
  }
}

function previewPayload(environment, ids, expired) {
  return {
    scope: ids.length === 1 ? 'SINGLE' : 'BATCH', selected: ids, previewId: `preview-${ids.length}-${environment}`,
    environment, accountId, createdAt: expired ? now - 121000 : now,
    expiresAt: expired ? now - 1000 : now + 120000,
    stateDigest: 'a'.repeat(64),
    items: ids.map(id => ({ sessionId: id, strategyName: '双均线', instId: 'BTC-USDT-SWAP', bar: '15m',
      status: 'RUNNING', direction: 'LONG', reduceOnly: true, managedPosition: 1, closableVolume: 1,
      reconciliationStatus: 'MATCHED', orders: [
        { clientOrderId: 'strategy-order-1', status: 'NOTTRADED', direction: 'LONG', volume: 1, traded: 0 },
        { clientOrderId: 'strategy-close-1', status: 'NOTTRADED', direction: 'SHORT', volume: 1, traded: 0 },
      ], reduceOnlyOrders: [{ clientOrderId: 'strategy-close-1', status: 'NOTTRADED', direction: 'SHORT',
        volume: 1, traded: 0 }], excluded: false, reason: null })),
    manualOrdersExcluded: [{ instId: 'ETH-USDT-SWAP', clientOrderId: 'manual-order-1', status: 'NOTTRADED',
      direction: 'LONG', volume: 1, traded: 0 }],
    manualPositionsExcluded: [],
  }
}

function resultPayload(environment, ids, previewId) {
  return {
    previewId, environment, at: now, complete: true, accepted: ids.map(id => ({ sessionId: id, orderId: 'exchange-close-1', fillStatus: 'PENDING' })),
    filled: [], unconfirmed: [], rejected: [],
    items: ids.map(id => ({ sessionId: id, status: 'ACCEPTED', direction: 'LONG', reduceOnly: true,
      closableVolume: 1, filledVolume: 0, fillStatus: 'PENDING', pendingReconcile: false,
      orderId: 'exchange-close-1', reason: null })),
  }
}

let serverEnvironment = 'DEMO'
let previewExpired = false
let requestLog = []

async function stubApi(route) {
  const request = route.request()
  const url = new URL(request.url())
  const path = url.pathname
  const method = request.method()
  const body = method === 'POST' ? request.postDataJSON() : null
  const json = (value, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(value) })
  if (path === '/api/auth/session') {
    return json({ csrfToken: 'csrf-test-only', configured: true,
      user: { username: 'operator', accountId, canTrade: true, canTradeDemo: true, readOnly: false } })
  }
  if (path === '/api/quant/templates') {
    return json({ engine: {}, templates: [{ id: 'double-ma', name: '双均线', allowedBars: ['15m'],
      parameters: [{ key: 'fast_window', type: 'integer', min: 2, max: 98, default: 10 },
        { key: 'slow_window', type: 'integer', min: 3, max: 99, default: 20 }] }] })
  }
  const environment = path.includes('/quant/real/') ? 'REAL' : 'DEMO'
  if (path === `/api/quant/${environment === 'REAL' ? 'real' : 'live'}/state`) {
    if (url.searchParams.get('view') === 'summary') return json([])
    return json(statePayload(serverEnvironment))
  }
  const previewMatch = /^\/api\/quant\/(live|real)\/sessions\/close-batch\/preview$/.exec(path)
  if (previewMatch && method === 'POST') {
    const env = previewMatch[1] === 'real' ? 'REAL' : 'DEMO'
    requestLog.push({ method, path, body })
    return json(previewPayload(env, [...body.sessionIds], previewExpired))
  }
  const closeMatch = /^\/api\/quant\/(live|real)\/sessions\/close-batch$/.exec(path)
  if (closeMatch && method === 'POST') {
    const env = closeMatch[1] === 'real' ? 'REAL' : 'DEMO'
    requestLog.push({ method, path, body })
    return json(resultPayload(env, [...body.sessionIds], body.previewId))
  }
  requestLog.push({ method, path, body })
  return json({})
}

await mkdir(resultDir, { recursive: true })
const browser = await chromium.launch({
  headless: true,
  executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined,
})
const results = []

try {
  for (const viewport of [{ width: 1440, height: 940, name: 'desktop' }, { width: 390, height: 940, name: 'mobile' }]) {
    const context = await browser.newContext({ viewport: { width: viewport.width, height: viewport.height } })
    const page = await context.newPage()
    const errors = []
    page.on('pageerror', error => errors.push(`pageerror: ${error.message}`))
    page.on('console', message => {
      if (message.type() === 'error' && !message.text().includes('WebSocket connection')) errors.push(`console: ${message.text()}`)
    })
    await page.route('**/api/**', stubApi)

    serverEnvironment = 'DEMO'
    previewExpired = false
    requestLog = []
    await page.goto(`${baseUrl}/quant-strategies`)
    await page.getByRole('button', { name: /预览一键平仓/ }).waitFor()

    await page.getByRole('button', { name: /预览一键平仓/ }).click()
    await page.getByRole('heading', { name: '一键平仓范围预览' }).waitFor()
    const previewText = await page.getByRole('region', { name: '一键平仓预览' }).innerText()
    assert.match(previewText, /账号 1a027754/)
    assert.match(previewText, /多头/)
    assert.match(previewText, /仅减仓 · 1 笔/)
    assert.match(previewText, /排除人工\/无归属挂单 1 笔/)
    assert.equal(requestLog.filter(item => item.path.endsWith('/sessions/close-batch')).length, 0)
    await page.getByRole('button', { name: '取消' }).click()
    await page.getByRole('heading', { name: '一键平仓范围预览' }).waitFor({ state: 'detached' })
    assert.equal(requestLog.filter(item => item.path.endsWith('/sessions/close-batch')).length, 0)

    await page.getByRole('button', { name: /预览并停止平仓/ }).click()
    await page.getByRole('heading', { name: '单项平仓预览' }).waitFor()
    const singlePreview = requestLog.filter(item => item.path.endsWith('/sessions/close-batch/preview')).at(-1)
    assert.deepEqual(singlePreview.body.sessionIds, [sessionId])
    assert.ok(requestLog.every(item => !item.path.endsWith('/stop-and-close')))
    await page.getByRole('button', { name: '取消' }).click()

    previewExpired = true
    await page.getByRole('button', { name: /预览并停止平仓/ }).click()
    await page.getByText(/预览已过期，必须重新生成/).waitFor()
    assert.equal(await page.getByRole('button', { name: '确认模拟平仓' }).isDisabled(), true)
    await page.getByRole('button', { name: '取消' }).click()
    previewExpired = false
    await context.close()

    const liveContext = await browser.newContext({ viewport: { width: viewport.width, height: viewport.height } })
    const livePage = await liveContext.newPage()
    livePage.on('pageerror', error => errors.push(`real pageerror: ${error.message}`))
    await livePage.route('**/api/**', stubApi)
    serverEnvironment = 'REAL'
    requestLog = []
    await livePage.goto(`${baseUrl}/quant-real`)
    await livePage.getByRole('button', { name: /预览一键平仓/ }).waitFor()
    await livePage.getByRole('button', { name: /预览一键平仓/ }).click()
    await livePage.getByRole('heading', { name: '一键平仓范围预览' }).waitFor()
    const confirmReal = livePage.getByRole('button', { name: '确认真实平仓' })
    const checks = livePage.getByRole('checkbox')
    assert.equal(await confirmReal.isDisabled(), true)
    await checks.nth(0).check()
    assert.equal(await confirmReal.isDisabled(), true)
    await checks.nth(1).check()
    assert.equal(await confirmReal.isDisabled(), false)
    await confirmReal.click()
    await livePage.getByRole('heading', { name: '平仓执行结果' }).waitFor()
    const closeRequest = requestLog.find(item => item.path === '/api/quant/real/sessions/close-batch')
    assert.equal(closeRequest.body.confirmClose, true)
    assert.equal(closeRequest.body.confirmReal, true)
    assert.match(closeRequest.body.previewId, /^preview-\d+-REAL$/)
    assert.match(await livePage.getByRole('region', { name: '一键平仓预览' }).innerText(), /已受理 2 项 · 已成交 0 项/)
    assert.ok(requestLog.every(item => !item.path.endsWith('/stop-and-close')))

    const overflow = await livePage.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
    assert.ok(overflow <= 1, `horizontal overflow ${overflow}px`)
    await livePage.screenshot({ path: resolve(resultDir, `close-result-${viewport.name}.png`), fullPage: true })
    await liveContext.close()
    assert.deepEqual(errors, [], `${viewport.name} browser errors`)
    results.push({ viewport: viewport.name, width: viewport.width, height: viewport.height, errors,
      screenshot: `close-result-${viewport.name}.png`,
      checked: ['batch-preview', 'manual-order-excluded', 'cancel-no-confirm', 'single-preview', 'no-stop-and-close',
        'expired-fail-closed', 'real-dual-confirmation', 'accepted-versus-filled'] })
  }
  await writeFile(resolve(resultDir, 'results.json'), JSON.stringify({
    generatedAt: new Date().toISOString(), browserVersion: browser.version(), results,
  }, null, 2))
  console.log(JSON.stringify({ ok: true, results }, null, 2))
} finally {
  await browser.close()
  app.server.closeAllConnections()
  app.server.close()
}
