import assert from 'node:assert/strict'
import http from 'node:http'
import { once } from 'node:events'
import { existsSync, readFileSync } from 'node:fs'
import { mkdtemp, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import {
  readOnlyReport, reportPath as apiReportPath, roundReportRoute, roundThreeFile,
} from '../config/roundOne.js'

const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')
const reportFile = new URL('../../output/v12-local/round-three.json', import.meta.url)
const hasReport = existsSync(reportFile)
const liveReport = () => JSON.parse(readFileSync(reportFile, 'utf8'))

function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'round-three-test', inlineTemplate: true })
  const scope = {}
  const script = content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [named, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || named] = Vue[named]
    }
    return ''
  }).replace(/^import .*$/gm, '').replace('export default', 'globalThis.view =')
  return bindings => {
    const context = { ...scope, AbortController, ...bindings }
    vm.runInNewContext(script, context)
    return context.view
  }
}

const third = compile('components/RoundThree12.vue')
const view = compile('views/QuantResearchView.vue')

function nodeText(node) {
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(nodeText).join('')
  return node?.children == null ? '' : nodeText(node.children)
}

function actions(api, props = {}) {
  let mount, unmount
  const component = third({ api, onMounted: callback => { mount = callback }, onBeforeUnmount: callback => { unmount = callback } })
  const setup = component.setup(props, { expose() {} })
  const render = () => setup({}, [])
  const buttons = () => {
    const found = []
    function collect(node) {
      if (node?.type === 'button') found.push(node)
      if (Array.isArray(node?.children)) node.children.forEach(collect)
    }
    collect(render())
    return found
  }
  return { mount, unmount, buttons, html: () => renderToString(render()) }
}

async function offline(data) {
  const component = third({})
  return renderToString(Vue.createSSRApp(component, { offlineReport: data }))
}

test('legacy round three link renders the unified decision page', async () => {
  const component = view({
    authSession: Vue.ref({ user: { canTrade: true, accountId: 'test' } }),
    useRoute: () => ({ query: { tab: 'round-three' } }), useRouter: () => ({}),
    history: JSON.parse(source('research-history.json')),
    defineAsyncComponent: loader => () => Vue.h('div', 'legacy component must not mount'),
    StructureTrial: () => Vue.h('div'), UnifiedAccount: () => Vue.h('div'),
    ResearchMonitor: () => Vue.h('div'), FactorResearch: () => Vue.h('div'),
    CandidatePanel: () => Vue.h('div'),
  })
  const html = await renderToString(Vue.createSSRApp(component))
  assert.match(html, /多空决策/)
  assert.match(html, /所有研究能力已融合到多空决策/)
  assert.doesNotMatch(html, /RoundThree12\.vue|第三轮 · 小资金与 AI/)
})

test('round three config and authenticated route expose only a validated offline report', async t => {
  assert.match(roundThreeFile.replaceAll('\\', '/'), /output\/v12-local\/round-three\.json$/)
  assert.equal(apiReportPath('/api/quant/research/round-three?refresh=1'), 'round-three')
  assert.equal(apiReportPath('/api/quant/research/round-three-extra'), undefined)
  const permissions = { orders: false, live: false, aiOverride: false }
  const doc = {
    schemaVersion: 'V12.3-round3-4', version: 'V12.3', round: 3, mode: 'offline',
    promotion: false, summary: { promotion: false }, permissions,
  }
  assert.equal(readOnlyReport(doc, 'round-three'), true)
  for (const unsafe of [
    { ...doc, mode: 'live' },
    { ...doc, permissions: { ...permissions, orders: true } },
    { ...doc, permissions: { ...permissions, live: true } },
    { ...doc, permissions: { ...permissions, aiOverride: true } },
    { ...doc, promotion: true },
    { ...doc, summary: { promotion: true } },
    { ...doc, schemaVersion: 'V12.3-round3-2' },
    { ...doc, round: 2 },
  ]) assert.equal(readOnlyReport(unsafe, 'round-three'), false)

  const dir = await mkdtemp(join(tmpdir(), 'round-three-'))
  t.after(() => rm(dir, { recursive: true, force: true }))
  const thirdFile = join(dir, 'round-three.json')
  await writeFile(thirdFile, JSON.stringify(doc))
  let authRequests = 0
  let authStatus = 200
  let received
  const auth = http.createServer((req, res) => {
    authRequests += 1
    received = { url: req.url, cookie: req.headers.cookie }
    res.writeHead(authStatus, { 'Content-Type': 'application/json' })
    res.end(JSON.stringify({ ok: authStatus === 200 }))
  }).listen(0, '127.0.0.1')
  await once(auth, 'listening')
  t.after(async () => {
    auth.closeAllConnections()
    await new Promise(resolve => auth.close(resolve))
  })
  const authTarget = `http://127.0.0.1:${auth.address().port}`
  const route = roundReportRoute(authTarget, join(dir, 'one.json'), join(dir, 'two.json'), thirdFile)
  const server = http.createServer((req, res) => route(req, res, () => {
    res.writeHead(404)
    res.end()
  })).listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(async () => {
    server.closeAllConnections()
    await new Promise(resolve => server.close(resolve))
  })
  const url = `http://127.0.0.1:${server.address().port}/api/quant/research/round-three?refresh=1`
  assert.equal((await fetch(url, { method: 'POST' })).status, 405)
  assert.equal(authRequests, 0)
  const allowed = await fetch(url, { headers: { cookie: 'COINSCOPE_SESSION=test' } })
  assert.equal(allowed.status, 200)
  assert.equal(allowed.headers.get('cache-control'), 'no-store')
  assert.deepEqual(await allowed.json(), doc)
  assert.deepEqual(received, { url: '/api/system/health', cookie: 'COINSCOPE_SESSION=test' })
  await writeFile(thirdFile, JSON.stringify({ ...doc, summary: { promotion: true } }))
  assert.equal((await fetch(url)).status, 503)
  await writeFile(thirdFile, JSON.stringify(doc))
  authStatus = 403
  assert.equal((await fetch(url)).status, 403)
})

test('offline round three exposes all Q23-Q34 sections and switches details', { skip: !hasReport }, async () => {
  const report = liveReport()
  const page = actions({ get: () => assert.fail('unexpected fetch') }, { offlineReport: report })
  page.mount()
  const html = await page.html()
  for (const label of [
    'Q23', 'Q24', 'Q25', 'Q26', 'Q27', 'Q28', 'Q29', 'Q30', 'Q31', 'Q32', 'Q33', 'Q34',
    '统一决策 · 多开与杠杆', '交易前经济净期望', '因子等级 C / D / X', '四市场联动与描述性检验',
    'AI 六阶段门禁与无 AI 不变量', '运营成本与自主调度 · 本地只读状态', '本地已实现 · 尚未启动',
    '仅 scaffold 契约 · 无执行证据', 'Holm-Bonferroni', '节假日数据状态 X',
  ]) assert(html.includes(label), label)
  assert(html.includes(report.id), 'visible report id does not match JSON')
  assert(html.includes(report.accountPositionBoundary.statementZh))
  assert.match(html, /离线研究不建议新增仓位；当前账户实际持仓未核验。/)
  assert.match(html, /accountPositionsVerified = 否/)
  assert.doesNotMatch(html, /维持空仓/)
  assert.match(html, /Provider \/ 提案数量<\/dt><dd>未配置 \/ 0/)
  assert.match(html, /模拟盘候选/)
  assert.match(html, /服务器成本 \/ 分摊<\/small><b>未知/)
  assert.doesNotMatch(html, /重新读取|role="alert"/)

  const sizingButton = page.buttons().find(button => nodeText(button.children).trim() === 'SPY')
  assert(sizingButton)
  sizingButton.props.onClick()
  const selectedSizing = await page.html()
  assert.match(selectedSizing, /SPY · 标普 500 ETF/)
  assert.match(selectedSizing, /694\.59/)

  const candidateButton = page.buttons().find(button => nodeText(button.children).trim() === 'QQQ · 空')
  assert(candidateButton)
  candidateButton.props.onClick()
  const selectedCandidate = await page.html()
  assert.match(selectedCandidate, /0\.94 \/ 12 小时/)
  assert.match(selectedCandidate, /no_existing_positions_provided/)

  const gateRow = page.buttons().find(button => nodeText(button.children).trim() === 'BTC · 多')
  assert(gateRow)
  gateRow.props.onClick()
  const insufficientGate = await page.html()
  assert.match(insufficientGate, /训练观测不足，本轮不计算预期净额/)

  const leadButton = page.buttons().find(button => nodeText(button.children).trim() === 'QQQ → BTC')
  assert(leadButton)
  leadButton.props.onClick()
  assert.match(await page.html(), /纳指领先 BTC/)

  const xFilter = page.buttons().find(button => {
    return nodeText(button.children).includes('X · 数据不足')
  })
  assert(xFilter)
  xFilter.props.onClick()
  const missingFactors = await page.html()
  assert.match(missingFactors, /持仓量变化/)
  assert.doesNotMatch(missingFactors, /4H 时间序列动量/)

  const factorButton = page.buttons().find(button => nodeText(button.children).trim() === '持仓量变化')
  assert(factorButton)
  factorButton.props.onClick()
  assert.match(await page.html(), /historical open interest by instrument/)
})

test('malformed round three reports cannot display any research section', { skip: !hasReport }, async () => {
  for (const mutate of [
    data => { data.schemaVersion = 'V12.3-round3-1' },
    data => { data.mode = 'live' },
    data => { data.permissions.orders = true },
    data => { data.summary.promotion = true },
    data => { data.accountPositionBoundary.statementZh = '维持空仓；零晋级。' },
    data => { data.accountPositionBoundary.accountPositionsVerified = true },
    data => { data.q23Sizing.products[0].plannedRiskUsdt = 50 },
    data => { delete data.q23Sizing.products[0].riskScenarios },
    data => { data.q24Portfolio.capabilities.multiProduct = false },
    data => { data.q24Portfolio.allocationScope = '' },
    data => { data.q25Opportunity.candidates[0].eligible = true },
    data => { data.q25Opportunity.candidates[0].correlation = 0.2 },
    data => { data.q26Funding.products.BTC.lookback7d.verdict = '' },
    data => { data.q27Timeframes.variants.find(item => item.key === 'full').test.netUsdt = 99 },
    data => { data.q27Timeframes.roleVerdicts[0].trainDeltaUsdt = 99 },
    data => { delete data.q27Timeframes.variants },
    data => { data.q28CostGate.evaluations[0].pass = true },
    data => { data.q28CostGate.evaluations[1].expectedNetBps = 0 },
    data => { data.q28CostGate.capitalOpportunityScenarios['5%'].passedExpectedNet = 0 },
    data => { data.q29Factors.factors.find(item => item.id === 'open_interest').costContribution = {} },
    data => { data.q29Factors.multiplicity.trainSignificant = ['trend_momentum'] },
    data => { data.q30CrossMarket.unavailable[0].status = 'C' },
    data => { data.q30CrossMarket.usOpenBtcVolatility.holidayDataStatus = 'complete' },
    data => { data.aiResearch.canExecute = true },
    data => { data.aiResearch.proposalPipelineAvailable = true },
    data => { data.q32Deterministic.aiCanOverride = true },
    data => { data.ops.serverTouched = true },
    data => { data.ops.itemSummary.Q31.status = 'local_implementation' },
    data => { data.aiCost.calls = 1 },
    data => { data.scheduler.daemonRunning = true },
    data => { data.scheduler.cadences.pop() },
    data => { data.summary.ops.daemonRunning = true },
    data => { data.summary.ops.aiPipelineExecutionEvidence = true },
  ]) {
    const data = liveReport()
    mutate(data)
    const html = await offline(data)
    assert.match(html, /role="alert"/, String(mutate))
    assert.doesNotMatch(html, /统一决策 · 多开与杠杆|本地已实现 · 尚未启动/, String(mutate))
  }
})

test('online round three uses its GET, hides stale results after errors and aborts on unmount', { skip: !hasReport }, async () => {
  let signal, forbidden = false
  const page = actions({ async get(path, options) {
    assert.equal(path, '/quant/research/round-three')
    signal = options.signal
    if (forbidden) throw { response: { status: 403 } }
    return { data: liveReport() }
  } })
  page.mount()
  await new Promise(resolve => setImmediate(resolve))
  assert.match(await page.html(), /统一决策 · 多开与杠杆/)
  forbidden = true
  await page.buttons()[0].props.onClick()
  const denied = await page.html()
  assert.match(denied, /无权/)
  assert.doesNotMatch(denied, /统一决策 · 多开与杠杆|离线研究不建议新增仓位/)
  page.unmount()
  assert.equal(signal.aborted, true)
})
