import assert from 'node:assert/strict'
import http from 'node:http'
import { once } from 'node:events'
import { existsSync } from 'node:fs'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'
import { createProductionServer } from '../server.mjs'

const repositoryRoot = resolve(fileURLToPath(new URL('../..', import.meta.url)))
const frontendRoot = resolve(repositoryRoot, 'frontend')
const resultDir = resolve(repositoryRoot, 'output/playwright/v12-16a-income-loading')
const baseline = JSON.parse(await readFile(
  resolve(frontendRoot, 'tests/fixtures/incomeMigrationBaseline.json'),
  'utf8',
))

const accountA = '00000000-0000-0000-0000-000000000000'
const accountB = '11111111-1111-1111-1111-111111111111'
const digest = character => `sha256:${character.repeat(64)}`
const asOfMillis = Date.parse(baseline.income.input.asOf)
const asOf = new Date(asOfMillis).toISOString()
const from = new Date(asOfMillis - 7 * 24 * 60 * 60 * 1000).toISOString()

let mode = 'pending'
let signedIn = 'a'
const requests = []
const held = []

function user(identity) {
  return {
    username: identity === 'b' ? 'relogin-user' : 'local-test',
    accountId: identity === 'b' ? accountB : accountA,
    canTrade: true,
    canTradeDemo: true,
    readOnly: false,
  }
}

function amountFor(environment) {
  if (mode === 'login') return signedIn === 'b' ? 105 : 95
  return environment === 'REAL' ? 105 : 95
}

function strategyName(environment) {
  if (mode === 'login' && signedIn === 'b') return '重登后当前策略'
  return `${environment} 当前策略`
}

function attributionLabel(environment) {
  if (mode === 'login' && signedIn === 'b') return '重登后归因'
  return `${environment} 归因`
}

function incomeFixture(environment) {
  const net = amountFor(environment)
  const gross = net + 5
  const data = structuredClone(baseline.income.input)
  data.environment = environment
  data.asOf = asOf
  data.asOfMillis = asOfMillis
  data.from = from
  data.grossRealizedPnl = gross
  data.tradingFees = -2
  data.fundingPnl = -3
  data.netRealizedPnl = net
  data.reconciliation.computedNetRealizedPnl = net
  data.reconciliation.reportedNetRealizedPnl = net
  data.reconciliation.reportedBalanceChange = net + data.reconciliation.netExternalFlow
  data.calendar = data.calendar.map((day, index) => {
    const active = index === 7
    return {
      ...day,
      date: new Date(asOfMillis - (7 - index) * 86400000 + 8 * 3600000)
        .toISOString()
        .slice(0, 10),
      partial: index === 0 || index === 7,
      netRealizedPnl: active ? net : 0,
      markets: active ? [{
        instId: 'BTC-USDT-SWAP',
        billCount: 2,
        grossRealizedPnl: gross,
        tradingFees: -2,
        fundingPnl: -3,
        netRealizedPnl: net,
      }] : [],
    }
  })
  data.message = `${environment === 'DEMO' ? '模拟盘' : '实盘'}近7天账单已完整核对。`
  return data
}

function strategyFixture(environment) {
  const net = amountFor(environment)
  return {
    currency: 'USDT',
    environment,
    scope: `${environment}_STRATEGIES_7D`,
    from,
    asOf,
    complete: true,
    unattributedFundingPnl: 0,
    unattributedNetRealizedPnl: net,
    strategies: [{
      sessionId: `${environment.toLowerCase()}-session`,
      instId: 'BTC-USDT-SWAP',
      templateId: 'income-fixture',
      strategyName: strategyName(environment),
      bar: '4H',
      tradeBillCount: 1,
      grossRealizedPnl: net + 5,
      tradingFees: -2,
      fundingPnl: -3,
      netRealizedPnl: net,
      reconciled: true,
    }],
  }
}

function attributionFixture(environment) {
  const net = amountFor(environment)
  const gross = net + 5
  const row = {
    key: 'manual',
    label: attributionLabel(environment),
    kind: 'STRATEGY',
    instId: 'BTC-USDT-SWAP',
    direction: 'LONG',
    billCount: 1,
    grossRealizedPnl: gross,
    tradingFees: -2,
    fundingPnl: -3,
    netRealizedPnl: net,
    attributed: true,
    sessionId: `${environment.toLowerCase()}-session`,
    strategyVersionId: `version-${environment.toLowerCase()}`,
    strategyName: attributionLabel(environment),
    templateId: 'income-fixture',
    bar: '4H',
    parametersDigest: digest('c'),
    frozenAt: asOf,
  }
  return {
    currency: 'USDT',
    scope: 'INCOME_ATTRIBUTION_7D',
    environment,
    from,
    asOf,
    asOfMillis,
    complete: true,
    billCount: 1,
    tradeBillCount: 1,
    fundingBillCount: 0,
    netRealizedPnl: net,
    grossRealizedPnl: gross,
    tradingFees: -2,
    fundingPnl: -3,
    fillCount: 1,
    fillDuplicateIgnoredCount: 0,
    fillScanComplete: true,
    fillSetDigest: digest('b'),
    billSetDigest: digest('a'),
    accountId: `okx-${environment.toLowerCase()}-fixture`,
    dimensions: {
      market: {
        dimension: 'MARKET',
        attributedNet: net,
        unattributedNet: 0,
        totalNet: net,
        difference: 0,
        reconciles: true,
        rows: [row],
      },
      direction: {
        dimension: 'DIRECTION',
        attributedNet: net,
        unattributedNet: 0,
        totalNet: net,
        difference: 0,
        reconciles: true,
        rows: [row],
      },
      strategy: {
        dimension: 'STRATEGY',
        attributedNet: net,
        unattributedNet: 0,
        totalNet: net,
        difference: 0,
        reconciles: true,
        rows: [row],
      },
    },
    items: [{
      billId: `${environment.toLowerCase()}-bill`,
      ts: asOfMillis - 1000,
      instId: 'BTC-USDT-SWAP',
      subType: '5',
      trade: true,
      funding: false,
      pnl: net + 2,
      fee: -2,
      net,
      balanceChange: net,
      attributionKind: 'STRATEGY',
      reason: 'ORDER_NOT_OWNED_BY_STRATEGY',
      matchSource: 'BILL_ID',
      sessionId: `${environment.toLowerCase()}-session`,
      strategyVersionId: `version-${environment.toLowerCase()}`,
      strategyName: attributionLabel(environment),
      templateId: 'income-fixture',
      bar: '4H',
      direction: 'LONG',
      orderId: `manual-${environment}`,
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

function overviewFixture(environment) {
  return {
    environment,
    at: Date.now(),
    connection: { environment, connected: true, posMode: 'net_mode' },
    account: {
      equity: 300,
      available: 200,
      frozen: 0,
      unrealizedPnl: 0,
      valuationComplete: true,
    },
    positions: [],
    pending: [],
  }
}

function shouldHold(path) {
  const auxiliary = path.endsWith('/strategy-income') || path.endsWith('/income-attribution')
  if (!auxiliary) return false
  if (mode === 'pending') return true
  if (mode === 'switch') return path.startsWith('/api/quant/live/')
  if (mode === 'login') return signedIn === 'a'
  return false
}

function payloadFor(path) {
  const environment = path.startsWith('/api/quant/real/') ? 'REAL' : 'DEMO'
  if (path.endsWith('/overview')) return overviewFixture(environment)
  if (path.endsWith('/strategy-income')) return strategyFixture(environment)
  if (path.endsWith('/income-attribution')) return attributionFixture(environment)
  if (path.endsWith('/income')) return incomeFixture(environment)
  return {}
}

const fixture = http.createServer((request, response) => {
  requests.push(`${request.method} ${request.url}`)
  const parsed = new URL(request.url, 'http://localhost')
  const path = parsed.pathname
  const json = (body, status = 200) => {
    if (response.writableEnded || response.destroyed) return
    response.writeHead(status, {
      'Content-Type': 'application/json',
      'Cache-Control': 'no-store',
    })
    response.end(JSON.stringify(body))
  }
  if (request.method === 'POST' && path === '/api/auth/logout') {
    signedIn = null
    request.on('end', () => json({}))
    request.resume()
    return
  }
  if (request.method === 'POST' && path === '/api/auth/login') {
    signedIn = 'b'
    request.on('end', () => json({ user: user('b'), csrfToken: 'csrf-b', configured: true }))
    request.resume()
    return
  }
  if (path === '/api/auth/session') {
    json({
      user: signedIn === null ? null : user(signedIn),
      csrfToken: signedIn === null ? 'guest-csrf' : `csrf-${signedIn}`,
      configured: true,
    })
    return
  }
  if (mode === 'failure' && path.endsWith('/strategy-income')) {
    json({ detail: 'fixture auxiliary failure' }, 502)
    return
  }
  const payload = payloadFor(path)
  if (shouldHold(path)) {
    const entry = {
      path,
      environment: path.startsWith('/api/quant/real/') ? 'REAL' : 'DEMO',
      payload,
      response,
      closed: false,
    }
    response.on('close', () => { entry.closed = true })
    held.push(entry)
    return
  }
  json(payload)
})

fixture.listen(0, '127.0.0.1')
await once(fixture, 'listening')
const fixtureTarget = `http://127.0.0.1:${fixture.address().port}`

const app = createProductionServer({
  root: resolve(frontendRoot, 'dist'),
  apiTarget: fixtureTarget,
  researchTarget: fixtureTarget,
  wsTarget: fixtureTarget.replace('http:', 'ws:'),
})
app.server.listen(0, '127.0.0.1')
await once(app.server, 'listening')
const baseUrl = `http://127.0.0.1:${app.server.address().port}`

await mkdir(resultDir, { recursive: true })
const chromePath = process.env.PLAYWRIGHT_EXECUTABLE_PATH
  || (process.platform === 'win32' && existsSync('C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe')
    ? 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
    : undefined)
const browser = await chromium.launch({ headless: true, executablePath: chromePath })
const results = []

const waitFor = async (condition, label, timeout = 8000) => {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    if (await condition()) return
    await new Promise(resolveWait => setTimeout(resolveWait, 50))
  }
  throw Error(`timed out waiting for ${label}`)
}

const releaseHeld = (predicate = () => true) => {
  let released = 0
  for (const entry of held) {
    if (entry.closed || entry.response.writableEnded || !predicate(entry)) continue
    entry.response.writeHead(200, {
      'Content-Type': 'application/json',
      'Cache-Control': 'no-store',
    })
    entry.response.end(JSON.stringify(entry.payload))
    released++
  }
  return released
}

const captureIncome = async (page, filename) => {
  await page.evaluate(() => {
    const topbar = document.querySelector('.topbar')
    if (topbar) topbar.style.display = 'none'
  })
  await page.locator('.quant-income').screenshot({ path: resolve(resultDir, filename) })
}

const waitForIncomeAmount = async (page, amount, label) => {
  const value = page.locator('.quant-income .income-values strong').first()
  await waitFor(async () => (
    await value.count() > 0
    && (await value.textContent())?.trim() === amount
  ), label, 3000)
}

const runScenario = async (name, scenarioMode, check) => {
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } })
  const page = await context.newPage()
  const errors = []
  page.on('pageerror', error => errors.push(`pageerror: ${error.message}`))
  page.on('console', message => {
    if (message.type() === 'error' && !message.text().includes('Failed to load resource')) {
      errors.push(`console: ${message.text()}`)
    }
  })
  await page.route('**/*', route => {
    const target = new URL(route.request().url())
    if (target.origin === baseUrl) return route.continue()
    return route.abort()
  })
  mode = scenarioMode
  signedIn = 'a'
  requests.length = 0
  held.length = 0
  try {
    await check(page)
    assert.deepEqual(errors, [], `${name} browser errors`)
    results.push({ name, errors, passed: true })
  } finally {
    await context.close()
    releaseHeld()
  }
}

try {
  await runScenario('base-first-auxiliary-pending', 'pending', async page => {
    await page.goto(`${baseUrl}/income?env=demo`)
    await waitForIncomeAmount(page, '+95', 'base summary while auxiliary requests remain pending')
    assert.equal((await page.locator('.quant-income .income-values strong').first().innerText()).trim(), '+95')
    assert.equal((await page.locator('.quant-income .text-action').innerText()).trim(), '刷新收益')
    await page.getByText('策略明细读取中，账户收益已更新。', { exact: true }).waitFor()
    await page.getByText('盈利来源归因读取中，账户收益已更新。', { exact: true }).waitFor()
    assert.ok(held.some(entry => entry.path.endsWith('/strategy-income')))
    assert.ok(held.some(entry => entry.path.endsWith('/income-attribution')))
    assert.equal(releaseHeld(), 2)
    await waitFor(
      async () => (await page.locator('.quant-income').textContent()).includes('DEMO 当前策略'),
      'pending auxiliary completion',
    )
    await captureIncome(page, 'base-first-auxiliary-pending.png')
  })

  await runScenario('auxiliary-failure-isolated', 'failure', async page => {
    await page.goto(`${baseUrl}/income?env=demo`)
    await waitForIncomeAmount(page, '+95', 'base summary in failure scenario')
    await page.getByText('策略明细暂未更新，账户收益不受影响，请稍后刷新。', { exact: true }).waitFor()
    assert.equal((await page.locator('.quant-income .income-values strong').first().innerText()).trim(), '+95')
    assert.equal(await page.locator('.quant-income [role="alert"]').count(), 0)
    const attributionDetails = page.locator('.quant-income .attribution-section')
    await attributionDetails.locator('summary').click()
    await waitFor(
      async () => (await attributionDetails.textContent()).includes('DEMO 归因'),
      'successful attribution section',
    )
    await captureIncome(page, 'auxiliary-failure-isolated.png')
  })

  await runScenario('environment-switch-old-response', 'switch', async page => {
    await page.goto(`${baseUrl}/income?env=demo`)
    await waitForIncomeAmount(page, '+95', 'DEMO base summary')
    assert.equal((await page.locator('.quant-income .income-values strong').first().innerText()).trim(), '+95')
    await waitFor(() => held.length >= 2, 'held DEMO auxiliary requests')
    await page.locator('.desk-tabs a').filter({ hasText: 'OKX 实盘' }).first().click()
    await page.waitForURL(/env=real/)
    await waitForIncomeAmount(page, '+105', 'REAL base summary')
    await waitFor(
      async () => (await page.locator('.quant-income').textContent()).includes('REAL 当前策略'),
      'REAL strategy section',
    )
    releaseHeld(entry => entry.environment === 'DEMO')
    await new Promise(resolveWait => setTimeout(resolveWait, 250))
    assert.equal((await page.locator('.quant-income').textContent()).includes('DEMO 当前策略'), false)
    assert.equal((await page.locator('.quant-income').textContent()).includes('REAL 当前策略'), true)
    await captureIncome(page, 'environment-switch-old-response.png')
  })

  await runScenario('logout-relogin-stale-response', 'login', async page => {
    await page.goto(`${baseUrl}/income?env=demo`)
    await waitForIncomeAmount(page, '+95', 'pre-logout base summary')
    assert.equal((await page.locator('.quant-income .income-values strong').first().innerText()).trim(), '+95')
    await waitFor(() => held.length >= 2, 'held pre-logout auxiliary requests')
    await page.locator('.profile-signout').click()
    await page.waitForURL(/\/login(?:\?|$)/)
    await page.locator('#login-username').fill('relogin-user')
    await page.locator('#login-password').fill('local-test-password')
    await page.locator('.login-submit').click()
    await page.waitForURL(url => !url.pathname.startsWith('/login'))
    await page.goto(`${baseUrl}/income?env=demo`)
    await waitForIncomeAmount(page, '+105', 'post-login summary')
    await waitFor(
      async () => (await page.locator('.quant-income').textContent()).includes('重登后当前策略'),
      'post-login strategy',
    )
    releaseHeld(entry => entry.path && entry.environment === 'DEMO')
    await new Promise(resolveWait => setTimeout(resolveWait, 250))
    const text = await page.locator('.quant-income').textContent()
    assert.equal(text.includes('重登后当前策略'), true)
    assert.equal(text.includes('DEMO 当前策略'), false)
    await captureIncome(page, 'logout-relogin-stale-response.png')
  })

  await writeFile(resolve(resultDir, 'results.json'), JSON.stringify({
    generatedAt: new Date().toISOString(),
    browserVersion: browser.version(),
    fixture: { kind: 'loopback-production-server', externalNetwork: false },
    results,
  }, null, 2) + '\n')
  console.log(JSON.stringify({ passed: true, scenarios: results.length, output: resultDir }))
} finally {
  releaseHeld()
  await browser.close()
  app.server.close()
  fixture.close()
}
