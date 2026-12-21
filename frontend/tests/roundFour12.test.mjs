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
  readOnlyReport, reportPath as apiReportPath, roundReportRoute, roundFourFile,
} from '../config/roundOne.js'

const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')
const reportFile = new URL('../../output/v12-local/round-four.json', import.meta.url)
const hasReport = existsSync(reportFile)
const liveReport = () => JSON.parse(readFileSync(reportFile, 'utf8'))

function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'round-four-test', inlineTemplate: true })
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

const fourth = compile('components/RoundFour12.vue')
const view = compile('views/QuantResearchView.vue')

function nodeText(node) {
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(nodeText).join('')
  return node?.children == null ? '' : nodeText(node.children)
}

function actions(api, props = {}) {
  let mount, unmount
  const component = fourth({
    api,
    onMounted: callback => { mount = callback },
    onBeforeUnmount: callback => { unmount = callback },
  })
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
  const component = fourth({})
  return renderToString(Vue.createSSRApp(component, { offlineReport: data }))
}

test('legacy round four link renders the unified decision page', async () => {
  const component = view({
    authSession: Vue.ref({ user: { canTrade: true, accountId: 'test' } }),
    useRoute: () => ({ query: { tab: 'round-four' } }), useRouter: () => ({}),
    history: JSON.parse(source('research-history.json')),
    defineAsyncComponent: loader => () => Vue.h('div', 'legacy component must not mount'),
    StructureTrial: () => Vue.h('div'), UnifiedAccount: () => Vue.h('div'),
    ResearchMonitor: () => Vue.h('div'), FactorResearch: () => Vue.h('div'),
    CandidatePanel: () => Vue.h('div'),
  })
  const html = await renderToString(Vue.createSSRApp(component))
  assert.match(html, /多空决策/)
  assert.match(html, /所有研究能力已融合到多空决策/)
  assert.doesNotMatch(html, /RoundFour12\.vue|第四轮 · 仓位与执行/)
})

test('round four config and authenticated route expose only a fail-closed offline report', async t => {
  assert.match(roundFourFile.replaceAll('\\', '/'), /output\/v12-local\/round-four\.json$/)
  assert.equal(apiReportPath('/api/quant/research/round-four?refresh=1'), 'round-four')
  assert.equal(apiReportPath('/api/quant/research/round-four-extra'), undefined)
  const permissions = { orders: false, live: false, aiOverride: false }
  const doc = {
    schemaVersion: 'V12.4-round4-2', version: 'V12.4', round: 4, mode: 'offline',
    promotion: false, connectionAttemptedByRunner: false,
    summary: { promotion: false, failClosed: true, promoted: [] }, permissions,
  }
  assert.equal(readOnlyReport(doc, 'round-four'), true)
  for (const unsafe of [
    { ...doc, mode: 'live' },
    { ...doc, permissions: { ...permissions, orders: true } },
    { ...doc, permissions: { ...permissions, live: true } },
    { ...doc, permissions: { ...permissions, aiOverride: true } },
    { ...doc, promotion: true },
    { ...doc, summary: { ...doc.summary, promotion: true } },
    { ...doc, summary: { ...doc.summary, failClosed: false } },
    { ...doc, summary: { ...doc.summary, promoted: ['BTC'] } },
    { ...doc, schemaVersion: 'V12.4-round4-1' },
    { ...doc, round: 3 },
    { ...doc, connectionAttemptedByRunner: true },
  ]) assert.equal(readOnlyReport(unsafe, 'round-four'), false)

  const dir = await mkdtemp(join(tmpdir(), 'round-four-'))
  t.after(() => rm(dir, { recursive: true, force: true }))
  const fourthFile = join(dir, 'round-four.json')
  await writeFile(fourthFile, JSON.stringify(doc))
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
  const route = roundReportRoute(authTarget, join(dir, 'one.json'), join(dir, 'two.json'),
    join(dir, 'three.json'), fourthFile)
  const server = http.createServer((req, res) => route(req, res, () => {
    res.writeHead(404)
    res.end()
  })).listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(async () => {
    server.closeAllConnections()
    await new Promise(resolve => server.close(resolve))
  })
  const url = `http://127.0.0.1:${server.address().port}/api/quant/research/round-four?refresh=1`
  assert.equal((await fetch(url, { method: 'POST' })).status, 405)
  assert.equal(authRequests, 0)
  const allowed = await fetch(url, { headers: { cookie: 'COINSCOPE_SESSION=test' } })
  assert.equal(allowed.status, 200)
  assert.equal(allowed.headers.get('cache-control'), 'no-store')
  assert.deepEqual(await allowed.json(), doc)
  assert.deepEqual(received, { url: '/api/system/health', cookie: 'COINSCOPE_SESSION=test' })
  await writeFile(fourthFile, JSON.stringify({ ...doc, summary: { ...doc.summary, promoted: ['BTC'] } }))
  assert.equal((await fetch(url)).status, 503)
  await writeFile(fourthFile, JSON.stringify(doc))
  authStatus = 403
  assert.equal((await fetch(url)).status, 403)
})

test('offline round four exposes Q35-Q46, unknown boundaries and interactive details', { skip: !hasReport }, async () => {
  const report = liveReport()
  const page = actions({ get: () => assert.fail('unexpected fetch') }, { offlineReport: report })
  page.mount()
  const html = await page.html()
  for (const label of [
    'Q35', 'Q36', 'Q37', 'Q38', 'Q39', 'Q40', 'Q41', 'Q42', 'Q43', 'Q44', 'Q45', 'Q46',
    '杠杆矩阵 · 未知即阻断新增风险', '双向持仓经济学 · 缓存拒绝，夹具分模式',
    '三批计划 · 禁止摊平与第四批', '风险定量 · 未知保证金与深度占位',
    '四档风险预算 · 同一批 176 个信号', '资本上限 · 现金缓冲与边界违例',
    '熔断阈值 · 操作故障保护与人工复位', '动态退出 · 八个家族同入口、同成本、同资金费',
    '机会队列 · 缓存 0 入选，夹具验证替换', '六阶段晋级门禁 · 零正式晋级',
    '权益、成交、费用与流水对账 · 模拟器不等于账户', '固定风险与复利风险 · 只用已结算对账权益',
  ]) assert(html.includes(label), label)
  assert(html.includes(report.id), 'visible report id does not match JSON')
  assert.match(html, /交易所数据未知 · 账户未核验 · 本地夹具不是实盘证据/)
  assert.match(html, /exchangeAccountVerified = 否/)
  assert.match(html, /accountPositionsVerified = 否/)
  assert.match(html, /正式策略晋级/)
  assert.match(html, /promotion = false/)
  assert.match(html, /holdBothAllowed = false/)
  assert.match(html, /exchangeObservedLeverage = 未知 \/ null/)
  assert.match(html, /deterministic_offline_fixture/)
  assert.match(html, /0 入选 \/ 8 拒绝/)
  assert.match(html, /模拟器 PASSED/)
  assert.doesNotMatch(html, /role="alert"|<form|重新读取/)

  const leverageButton = page.buttons().find(button => nodeText(button.children).trim() === 'QQQ')
  assert(leverageButton)
  leverageButton.props.onClick()
  const selectedLeverage = await page.html()
  assert.match(selectedLeverage, /QQQ · 纳指 ETF 检查点/)
  assert.match(selectedLeverage, /QQQ-USDT-SWAP:exchange_query_unavailable/)

  const sizingButton = page.buttons().findLast(button => nodeText(button.children).trim() === 'SPY')
  assert(sizingButton)
  sizingButton.props.onClick()
  const selectedSizing = await page.html()
  assert.match(selectedSizing, /SPY · 标普 500 ETF 定量明细/)
  assert.match(selectedSizing, /694\.59/)
  assert.match(selectedSizing, /交易所实际杠杆<\/dt><dd[^>]*>未知 \/ null/)

  const exitButton = page.buttons().find(button => nodeText(button.children).trim() === '时间退出')
  assert(exitButton)
  exitButton.props.onClick()
  const selectedExit = await page.html()
  assert.match(selectedExit, /时间退出 · time_exit/)
  assert.match(selectedExit, /-2\.502 USDT/)
  assert.match(selectedExit, /时间退出 <b>16<\/b>/)
})

test('malformed round four reports cannot display any research section', { skip: !hasReport }, async () => {
  for (const mutate of [
    data => { data.schemaVersion = 'V12.4-round4-1' },
    data => { data.mode = 'live' },
    data => { data.permissions.orders = true },
    data => { data.promotion = true },
    data => { data.fingerprint = '0'.repeat(64) },
    data => { data.summary.promotion = true },
    data => { data.summary.promoted = ['BTC'] },
    data => { data.summary.accountPositionsVerified = true },
    data => { data.summary.exchangeAccountVerified = true },
    data => { data.summary.keyResults.cachedQueueSelected = 1 },
    data => { data.data.accountBoundary.exchangeLeverageVerified = true },
    data => { data.data.assets.BTC.eligible = true },
    data => { data.q35Leverage.status = 'verified' },
    data => { data.q35Leverage.cachedCycles.BTC.exchangeObservedLeverage = 1 },
    data => { data.q35Leverage.cachedCycles.BTC.decision.decisions[0].allowNewRisk = true },
    data => { data.q35Leverage.crossSymbolCycle.decisions[0].symbol = 'QQQ-USDT-SWAP' },
    data => { data.q36Bidirectional.cachedScenario.holdBothAllowed = true },
    data => { data.q36Bidirectional.offlineFixture.decision.holdBothAllowed = false },
    data => { data.q36Bidirectional.executionLedger.netMode.oppositeNewRiskBlocked = false },
    data => { data.q37Batching.cachedMarketPlan.decision.allowed = true },
    data => { data.q37Batching.offlineFixtureFlow.guardCases.fourthBatch.allowed = true },
    data => { data.q38RiskSizing.cachedFailClosed.products.BTC.unknownExchangeFields.actualExchangeLeverage = 1 },
    data => { data.q38RiskSizing.cachedFailClosed.products.BTC.decision.approved = true },
    data => { data.q38RiskSizing.offlineFixture.products.BTC.decision.plannedStopRiskUsdt = 2 },
    data => { data.q39RiskScenarios.riskBudgetsUsdt[0] = 0.4 },
    data => { data.q39RiskScenarios.scenarios[0].finalEquityUsdt = 999 },
    data => { data.q39RiskScenarios.sameSignals[1] = data.q39RiskScenarios.sameSignals[0] },
    data => { data.q40CapitalLimits.cachedBaseRiskAllFour.evaluation.valid = true },
    data => { data.q40CapitalLimits.cachedHalfRiskPortfolio.evaluation.valid = false },
    data => { data.q40CapitalLimits.policy.minimumCashBufferUsdt = 0 },
    data => { data.q41CircuitBreakers.thresholds.dailyLossPausePct = 2 },
    data => { data.q41CircuitBreakers.cachedHypotheticalEquityCurve.transitions.pop() },
    data => { data.q41CircuitBreakers.offlineOperationalFaultFixtures.cases.disconnect.allowNewRisk = true },
    data => { data.q42DynamicExits.families.pop() },
    data => { data.q42DynamicExits.variants.time_exit.trades[0].netPnlUsdt = 99 },
    data => { data.q42DynamicExits.variants.atr_stop.trades[0].stopWidened = true },
    data => { data.q43OpportunityQueue.cachedCandidates.selectedCount = 1 },
    data => { data.q43OpportunityQueue.cachedCandidates.currentRegime = 'trend' },
    data => { data.q43OpportunityQueue.offlineFixture.decision.selected[0].opportunityId = 'other' },
    data => { data.q44Promotion.approved = true },
    data => { data.q44Promotion.highestStage = 'L5' },
    data => { data.q44Promotion.formalEvidencePresent = true },
    data => { data.q44Promotion.roundThreePromotedCandidates = ['BTC'] },
    data => { data.q44Promotion.evaluatorSelfCheckFixture.notPromotionEvidence = false },
    data => { data.q44Promotion.cachedEvidenceAssessment.reviewGates[0].gateId = 'otherGate' },
    data => { data.q45Audit.actualExchangeAccount.available = true },
    data => { data.q45Audit.offlineSimulatorFixture.audit.status = 'FAILED' },
    data => { data.q45Audit.missingSourceFailClosedFixture.riskAllowed = true },
    data => { data.q45Audit.offlineSimulatorFixture.audit.slippage.doubleDeductionInvariant = false },
    data => { data.q46Compounding.exchangeFailClosedScenario.tradesTaken = 1 },
    data => { data.q46Compounding.compoundPath.finalRealizedEquityUsdt = 999 },
    data => { data.q46Compounding.provenance.exchangeReconciliationVerified = true },
    data => { data.summary.decision = '可以新增仓位并晋级。' },
    data => { data.summary.offlineFixturesAreLiveEvidence = true },
  ]) {
    const data = liveReport()
    mutate(data)
    const html = await offline(data)
    assert.match(html, /role="alert"/, String(mutate))
    assert.doesNotMatch(html, /第四轮结论总览|Q35 杠杆矩阵与未知阻断|Q46 固定与复利风险基数/, String(mutate))
  }
})

test('online round four uses its GET, hides stale results after errors and aborts on unmount', { skip: !hasReport }, async () => {
  let signal, forbidden = false
  const page = actions({ async get(path, options) {
    assert.equal(path, '/quant/research/round-four')
    signal = options.signal
    if (forbidden) throw { response: { status: 403 } }
    return { data: liveReport() }
  } })
  page.mount()
  await new Promise(resolve => setImmediate(resolve))
  assert.match(await page.html(), /Q46 固定与复利风险基数/)
  forbidden = true
  await page.buttons()[0].props.onClick()
  const denied = await page.html()
  assert.match(denied, /无权/)
  assert.doesNotMatch(denied, /Q35 杠杆矩阵与未知阻断|交易所数据未知 · 账户未核验/)
  page.unmount()
  assert.equal(signal.aborted, true)
})
