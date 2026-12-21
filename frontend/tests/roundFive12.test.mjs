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
  readOnlyReport, reportPath as apiReportPath, roundReportRoute, roundFiveFile,
} from '../config/roundOne.js'
import * as roundFiveValidator from '../config/roundFive.js'

const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')
const reportFile = new URL('../../output/v12-local/round-five.json', import.meta.url)
const hasReport = existsSync(reportFile)
const liveReport = () => JSON.parse(readFileSync(reportFile, 'utf8'))
const { validRoundFiveReport } = roundFiveValidator
const adversarialNestedMutations = [
  {
    name: 'snapshot record kind missing',
    mutate(data) { delete data.q55Notifications.snapshot.records[0].kind },
  },
  {
    name: 'snapshot record kind null',
    mutate(data) { data.q55Notifications.snapshot.records[0].kind = null },
  },
  {
    name: 'redaction leakedFields null',
    mutate(data) { data.q55Notifications.redactionFixture.leakedFields = null },
  },
  {
    name: 'decision trace checks null',
    mutate(data) { data.q50DecisionTrace.decisionFixtures[0].trace.checks = null },
  },
  {
    name: 'validation rejection stages null',
    mutate(data) {
      data.q53AiResearch.validationRejections.plannedWithFailedStage.input.stages = null
    },
  },
  {
    name: 'visual matrix checks null',
    mutate(data) { data.q58VisualSystem.matrix.checks = null },
  },
  {
    name: 'visual matrix checks contain null',
    mutate(data) { data.q58VisualSystem.matrix.checks[0] = null },
  },
  {
    name: 'chart matrix specs null',
    mutate(data) { data.q51ChartLayers.matrix.specs = null },
  },
  {
    name: 'strategy drawdown null',
    mutate(data) { data.q49StrategyDetail.cachedStrategy.drawdown = null },
  },
  {
    name: 'actual fill clickback evidenceRefs null',
    mutate(data) { data.q51ChartLayers.clickbackFixtures.actualFill.evidenceRefs = null },
  },
  {
    name: 'risk rejection clickback factorSnapshot null',
    mutate(data) {
      data.q51ChartLayers.clickbackFixtures.riskRejection.factorSnapshot = null
    },
  },
  {
    name: 'real money confirmation targetIds null',
    mutate(data) {
      data.q56RiskControls.realMoneyFixture.withExplicitConfirmation.targetIds = null
    },
  },
  {
    name: 'workbench wait market item null',
    mutate(data) { data.q47Workbench.fixtureState.waitReason.perMarket[0] = null },
  },
  {
    name: 'strategy elimination record null',
    mutate(data) { data.q49StrategyDetail.cachedStrategy.eliminationRecords[0] = null },
  },
  {
    name: 'order payload targets null',
    mutate(data) { data.q49StrategyDetail.orderTraceFixture.order.payload.targets = null },
  },
  {
    name: 'calendar day trade null',
    mutate(data) { data.q52IncomeCenter.fixture.calendar[4].trades[0] = null },
  },
  {
    name: 'settlement cycle null',
    mutate(data) { data.q52IncomeCenter.fixture.settlementCycles[0] = null },
  },
  {
    name: 'settlement cycle utcDates null',
    mutate(data) { data.q52IncomeCenter.fixture.settlementCycles[0].utcDates = null },
  },
  {
    name: 'cached research finding null',
    mutate(data) { data.q53AiResearch.cachedDeterministicResearchTask.findings[0] = null },
  },
  {
    name: 'cached research elimination null',
    mutate(data) { data.q53AiResearch.cachedDeterministicResearchTask.eliminated[0] = null },
  },
  {
    name: 'fixture research candidate null',
    mutate(data) { data.q53AiResearch.taskLedgerFixture.candidates[0] = null },
  },
  {
    name: 'fixture research elimination null',
    mutate(data) { data.q53AiResearch.taskLedgerFixture.eliminated[0] = null },
  },
  ...[
    'abnormalFills',
    'protectionTriggers',
    'newFactors',
    'failedExperiments',
    'followUpTasks',
    'strategyHealth',
  ].map(key => ({
    name: `daily report ${key} item null`,
    mutate(data) { data.q54OperatingReports.dailyReportFixture[key][0] = null },
  })),
  {
    name: 'sparse workbench decisions',
    mutate(data) { delete data.q47Workbench.fixtureState.decisions[0] },
  },
  {
    name: 'sparse cached round three decisions',
    mutate(data) { delete data.q50DecisionTrace.cachedRoundThreeDecisions[0] },
  },
  {
    name: 'sparse income calendar',
    mutate(data) { delete data.q52IncomeCenter.fixture.calendar[0] },
  },
  {
    name: 'sparse visual viewports',
    mutate(data) { delete data.q58VisualSystem.matrix.viewports[0] },
  },
  {
    name: 'weekly review fullCosts.complete missing',
    mutate(data) {
      delete data.q54OperatingReports.weeklyReportFixture.profitabilityReview.fullCosts.complete
    },
  },
  {
    name: 'close-all planned command quantity missing',
    mutate(data) {
      delete data.q56RiskControls.previewFixtures.close_all_strategies.plannedCommands[4].quantity
    },
  },
  {
    name: 'summary workbench panel count missing',
    mutate(data) { delete data.summary.keyResults.workbenchCurrentUiPresentPanels },
  },
  {
    name: 'health check ageSeconds missing',
    mutate(data) {
      delete data.q57ServerHealth.healthFixtures.missingField.checks[9].ageSeconds
    },
  },
]

function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'round-five-test', inlineTemplate: true })
  const scope = {}
  const script = content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [named, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || named] = Vue[named]
    }
    return ''
  }).replace(/^import .*$/gm, '').replace('export default', 'globalThis.view =')
  return bindings => {
    const context = { ...scope, ...roundFiveValidator, AbortController, ...bindings }
    vm.runInNewContext(script, context)
    return context.view
  }
}

const fifth = compile('components/RoundFive12.vue')
const view = compile('views/QuantResearchView.vue')

function nodeText(node) {
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(nodeText).join('')
  return node?.children == null ? '' : nodeText(node.children)
}

function actions(api, props = {}) {
  let mount, unmount
  const component = fifth({
    api,
    onMounted: callback => { mount = callback },
    onBeforeUnmount: callback => { unmount = callback },
  })
  const setup = component.setup(props, { expose() {} })
  const render = () => setup({}, [])
  const nodes = type => {
    const found = []
    function collect(node) {
      if (node?.type === type) found.push(node)
      if (Array.isArray(node?.children)) node.children.forEach(collect)
    }
    collect(render())
    return found
  }
  const buttons = () => nodes('button')
  const inputs = () => nodes('input')
  return {
    mount, unmount, buttons, inputs,
    html: () => renderToString(render()),
    button(text) {
      return buttons().find(button => nodeText(button.children).replace(/\s+/g, ' ').trim().includes(text))
    },
  }
}

async function offline(data) {
  return renderToString(Vue.createSSRApp(fifth({ api: {} }), { offlineReport: data }))
}

test('legacy round five link renders the unified decision page', async () => {
  const component = view({
    authSession: Vue.ref({ user: { canTrade: true, accountId: 'test' } }),
    useRoute: () => ({ query: { tab: 'round-five' } }), useRouter: () => ({}),
    history: JSON.parse(source('research-history.json')),
    defineAsyncComponent: loader => () => Vue.h('div', 'legacy component must not mount'),
    StructureTrial: () => Vue.h('div'), UnifiedAccount: () => Vue.h('div'),
    ResearchMonitor: () => Vue.h('div'), FactorResearch: () => Vue.h('div'),
    CandidatePanel: () => Vue.h('div'),
  })
  const html = await renderToString(Vue.createSSRApp(component))
  assert.match(html, /多空决策/)
  assert.match(html, /所有研究能力已融合到多空决策/)
  assert.doesNotMatch(html, /RoundFive12\.vue|下载只读归档 JSON/)
})

test('round five config and authenticated route expose only a fail-closed offline report', async t => {
  assert.match(roundFiveFile.replaceAll('\\', '/'), /output\/v12-local\/round-five\.json$/)
  assert.equal(apiReportPath('/api/quant/research/round-five?refresh=1'), 'round-five')
  assert.equal(apiReportPath('/api/quant/research/round-five-extra'), undefined)
  const doc = liveReport()
  assert.equal(validRoundFiveReport(doc), true)
  assert.equal(readOnlyReport(doc, 'round-five'), true)
  for (const mutate of [
    data => { data.mode = 'live' },
    data => { data.permissions.network = true },
    data => { data.permissions.extra = false },
    data => { data.connectionAttemptedByRunner = true },
    data => { data.promotion = true },
    data => { data.summary.operationalCompliance = true },
    data => { data.summary.liveOperationalVerified = true },
    data => { data.summary.items.pop() },
    data => { data.id = '0'.repeat(64) },
    data => { data.manifest = 'round5/runs/other/manifest.json' },
  ]) {
    const unsafe = liveReport()
    mutate(unsafe)
    assert.equal(validRoundFiveReport(unsafe), false, String(mutate))
    assert.equal(readOnlyReport(unsafe, 'round-five'), false, String(mutate))
  }
  for (const { name, mutate } of adversarialNestedMutations) {
    const unsafe = liveReport()
    mutate(unsafe)
    assert.equal(validRoundFiveReport(unsafe), false, name)
    assert.equal(readOnlyReport(unsafe, 'round-five'), false, name)
  }
  for (const value of ['unsafe', 0, null, false, true]) {
    const candidate = liveReport()
    candidate.summary.keyResults.riskManualPositionsProtected = value
    assert.equal(validRoundFiveReport(candidate), value === true, String(value))
    assert.equal(readOnlyReport(candidate, 'round-five'), value === true, String(value))
  }

  const dir = await mkdtemp(join(tmpdir(), 'round-five-'))
  t.after(() => rm(dir, { recursive: true, force: true }))
  const fifthFile = join(dir, 'round-five.json')
  await writeFile(fifthFile, JSON.stringify(doc))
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
    join(dir, 'three.json'), join(dir, 'four.json'), fifthFile)
  const server = http.createServer((req, res) => route(req, res, () => {
    res.writeHead(404)
    res.end()
  })).listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(async () => {
    server.closeAllConnections()
    await new Promise(resolve => server.close(resolve))
  })
  const url = `http://127.0.0.1:${server.address().port}/api/quant/research/round-five?refresh=1`
  assert.equal((await fetch(url, { method: 'POST' })).status, 405)
  assert.equal(authRequests, 0)
  const allowed = await fetch(url, { headers: { cookie: 'COINSCOPE_SESSION=test' } })
  assert.equal(allowed.status, 200)
  assert.equal(allowed.headers.get('cache-control'), 'no-store')
  assert.deepEqual(await allowed.json(), doc)
  assert.deepEqual(received, { url: '/api/system/health', cookie: 'COINSCOPE_SESSION=test' })
  for (const value of ['unsafe', 0, null, false, true]) {
    const candidate = liveReport()
    candidate.summary.keyResults.riskManualPositionsProtected = value
    await writeFile(fifthFile, JSON.stringify(candidate))
    const response = await fetch(url)
    await response.arrayBuffer()
    assert.equal(response.status, value === true ? 200 : 503, String(value))
  }
  await writeFile(fifthFile, JSON.stringify(doc))
  for (const { name, mutate } of adversarialNestedMutations) {
    const unsafe = liveReport()
    mutate(unsafe)
    assert.equal(validRoundFiveReport(unsafe), false, name)
    assert.equal(readOnlyReport(unsafe, 'round-five'), false, name)
    await writeFile(fifthFile, JSON.stringify(unsafe))
    assert.equal((await fetch(url)).status, 503, name)
  }
  await writeFile(fifthFile, JSON.stringify(doc))
  await writeFile(fifthFile, JSON.stringify({ ...doc, permissions: { ...doc.permissions, riskExecution: true } }))
  assert.equal((await fetch(url)).status, 503)
  await writeFile(fifthFile, JSON.stringify(doc))
  authStatus = 403
  assert.equal((await fetch(url)).status, 403)
})

test('offline round five renders Q47-Q58 truthfully and uses no external or inline styling', { skip: !hasReport }, async () => {
  const report = liveReport()
  const html = await offline(report)
  for (const label of [
    'Q47', 'Q48', 'Q49', 'Q50', 'Q51', 'Q52', 'Q53', 'Q54', 'Q55', 'Q56', 'Q57', 'Q58',
    '统一交易工作台', '自动交易模块', '统一策略详情', '交易、等待与拒绝',
    '交易图层', '收益分析中心', 'AI 研究中心', '经营日报与周报',
    '分级消息通知', '一键风险控制', '服务器健康中心', '全站视觉统一',
  ]) assert(html.includes(label), label)
  assert.match(html, /真实运营核验/)
  assert.match(html, /未核验/)
  assert.match(html, /0 网络调用 · 0 风险执行/)
  assert.match(html, /离线完成 Q47-Q58/)
  assert.match(html, /真实运营仍为未核验/)
  assert.match(html, /UNKNOWN · 未执行实时探针/)
  assert.match(html, /无持久化收件箱 · 无真实送达/)
  assert.match(html, /仅预览 · 禁用执行/)
  assert.match(html, /离线报告禁用/)
  assert.match(html, /策略夹具/)
  assert.match(html, /浏览器验收未宣称完成/)
  assert.doesNotMatch(html, /role="alert"|<form|<link|<script| style=/i)
  assert.doesNotMatch(html, /https?:\/\//)
  assert.doesNotMatch(html, /已连接真实账户|已发送邮件|已执行风险操作|实盘盈利已验证/)
})

test('round five interactions switch only read-only views and inspect decisions, layers, income, risk and health', { skip: !hasReport }, async () => {
  const report = liveReport()
  let calls = 0
  const page = actions({ get() { calls += 1; throw new Error('unexpected fetch') } }, { offlineReport: report })
  page.mount()
  assert.equal(calls, 0)
  assert.match(await page.html(), /未知 \/ null/)
  assert.match(await page.html(), /当前真实可用项/)

  page.button('当前真实可用项').props.onClick()
  assert.match(await page.html(), /离线运行器未执行实时探针/)
  assert.match(await page.html(), /当前首页 UI 实际呈现<\/small><b>5 \/ 12/)
  assert.match(await page.html(), /currentAvailabilityMeaning|unified service health center/)
  page.button('确定性离线夹具').props.onClick()

  page.button('OKX 实盘').props.onClick()
  assert.match(await page.html(), /real_independent_authorization_required/)
  const checkbox = page.inputs().find(input => input.props.type === 'checkbox')
  assert(checkbox)
  checkbox.props.onChange({ target: { checked: true } })
  page.button('OKX 实盘').props.onClick()
  assert.match(await page.html(), /env-button real selected[^>]*>.*OKX 实盘/)
  assert.match(await page.html(), /demoToRealWithIndependentAuthorization/)
  assert.match(await page.html(), /自动启动 \/ 停止<\/dt><dd>否 \/ 否/)
  assert.equal(calls, 0)

  page.button('订单溯源').props.onClick()
  assert.match(await page.html(), /fixture-order-001/)
  page.button('查看证据点击回看').props.onClick()
  assert.match(await page.html(), /wrongDefinitionDigest/)
  page.button('策略与表现').props.onClick()

  page.button('等待夹具').props.onClick()
  assert.match(await page.html(), /close_above_resistance/)
  assert.match(await page.html(), /AI 辅助说明夹具/)

  page.button('趋势').props.onClick()
  assert.match(await page.html(), /当前 6 \/ 12 层/)
  page.button('QQQ').props.onClick()
  page.button('cached-trend-qqq').props.onClick()
  assert.match(await page.html(), /MARKER · trend/)
  assert.match(await page.html(), /当时市场/)
  assert.match(await page.html(), /模型历史成交（非交易所成交回报）/)
  assert.match(await page.html(), /usesPlanTriggerOrInvalidAsZone = false/)
  page.button('风控拒绝').props.onClick()
  assert.match(await page.html(), /当前 7 \/ 12 层/)
  page.button('恢复默认图层').props.onClick()
  assert.match(await page.html(), /当前 5 \/ 12 层/)

  page.button('昨日').props.onClick()
  assert.match(await page.html(), /2026-12-16 昨日/)
  page.buttons().find(button => nodeText(button.children).startsWith('2026-12-14+')).props.onClick()
  assert.match(await page.html(), /无交易原因 · cost_gate_and_portfolio_gate_not_passed/)
  page.button('UTC 资金费结算周期').props.onClick()
  assert.match(await page.html(), /UTC 8H FUNDING CYCLE/)

  page.button('任务账本夹具').props.onClick()
  assert.match(await page.html(), /不是实际研究进度/)
  assert.match(await page.html(), /completedStageCount|完成阶段<\/dt><dd>7 \/ 7/)
  assert.match(await page.html(), /已发布任务摘要可复算 = true/)
  assert.match(await page.html(), /planned \+ failed 拒绝 = true/)

  page.button('周报夹具').props.onClick()
  assert.match(await page.html(), /2026-12-14 至 2026-12-20/)
  assert.match(await page.html(), /周报盈利复核声明 false/)
  assert.match(await page.html(), /完整复核 false/)
  assert.match(await page.html(), /缺失 drawdown \/ fullCosts \/ capitalOpportunity \/ outOfSample \/ concentration/)
  page.button('完整复核周报夹具').props.onClick()
  assert.match(await page.html(), /完整复核 true/)
  assert.match(await page.html(), /完整成本后净额 \+0\.44 USDT/)
  assert.match(await page.html(), /样本外 独立证据/)
  assert.match(await page.html(), /资本 200 \/ 7 天/)
  assert.match(await page.html(), /合理性上限 \+38\.36 USDT/)

  page.button('重要 4').props.onClick()
  assert.match(await page.html(), /当前显示 4 \/ 13 条/)
  assert.match(await page.html(), /position_opened/)
  assert.match(await page.html(), /策略夹具/)
  page.button('全部 13').props.onClick()
  page.buttons().find(button => nodeText(button.children).includes('strategy_paused')).props.onClick()
  assert.match(await page.html(), /已升级（important → emergency）/)
  assert.match(await page.html(), /重要 → 紧急/)
  assert.match(await page.html(), /乱序输入夹具 · 首次 2026-12-17T00:02:00Z → 最近 2026-12-17T00:20:00Z/)
  assert.match(await page.html(), /同时间冲突夹具 · 到达顺序决胜 是 · 内容版本 1 → 2/)

  page.button('只平多头').props.onClick()
  assert.match(await page.html(), /offline_preview_only<\/span><h4>只平多头/)
  assert.match(await page.html(), /执行 只平多头（离线报告禁用）/)
  assert.match(await page.html(), /demo-manual-spy-long/)
  page.button('全部策略平仓').props.onClick()
  assert.match(await page.html(), /stop_strategy → stop_strategy → stop_strategy → cancel_order/)
  assert.match(await page.html(), /0\.0200 \/ 0\.0100 \/ 0\.0100/)
  assert.match(await page.html(), /NOTTRADED|PARTTRADED|SUBMITTING/)
  assert.match(await page.html(), /确认时复核 · changedState/)
  assert.match(await page.html(), /account_mismatch · reconciliation_account_mismatch/)
  assert.match(await page.html(), /最终证据一一对应 · 目标 true · 订单 true · 去重 true/)
  page.button('partial').props.onClick()
  assert.match(await page.html(), /PARTIAL_PENDING_RECONCILIATION/)
  assert.match(await page.html(), /最终证据 是/)
  page.button('verifiedCancelAllowedNewRisk').props.onClick()
  assert.match(await page.html(), /VERIFIED_APPLIED/)
  assert.match(await page.html(), /新增风险 true/)
  page.button('accountBindingMismatch').props.onClick()
  assert.match(await page.html(), /final_state_account_mismatch/)
  page.button('excessiveCancelFill').props.onClick()
  assert.match(await page.html(), /order_evidence_filled_quantity_exceeds_quantity/)
  page.button('latencyFillWithoutRereconciliation').props.onClick()
  assert.match(await page.html(), /仓位\/风险再对账需要 是 · 已验证 否/)
  page.button('latencyFillWithVerifiedRereconciliation').props.onClick()
  assert.match(await page.html(), /仓位\/风险再对账需要 是 · 已验证 是/)
  assert.match(await page.html(), /新增风险 true/)

  page.button('criticalDown · DOWN').props.onClick()
  assert.match(await page.html(), /故障 · DOWN/)
  assert.match(await page.html(), /健康策略夹具 · 非实时数据/)
  page.button('missingStatusAndEmptyValue · UNKNOWN').props.onClick()
  assert.match(await page.html(), /missing_reported_status/)
  assert.match(await page.html(), /missing_or_empty_value/)
  assert.match(await page.html(), /空值（空字符串）|未知 \/ null/)
  page.button('实际离线快照').props.onClick()
  assert.match(await page.html(), /UNKNOWN · 未执行实时探针/)
  assert.match(await page.html(), /10 项 UNKNOWN、4 项 STALE/)
  assert.equal(calls, 0)
  page.unmount()
})

test('malformed round five reports cannot display any operation section', { skip: !hasReport }, async () => {
  for (const mutate of [
    data => { data.schemaVersion = 'V12.5-round5-0' },
    data => { data.mode = 'live' },
    data => { data.permissions.network = true },
    data => { data.permissions.extra = false },
    data => { data.connectionAttemptedByRunner = true },
    data => { data.id = '0'.repeat(64) },
    data => { data.manifest = 'round5/runs/other/manifest.json' },
    data => { data.limitations.pop() },
    data => { data.data.networkAccessAttempted = true },
    data => { data.data.accountBoundary.exchangeAccountVerified = true },
    data => { data.data.assets.BTC.eligible = true },
    data => { data.data.periods['4H'].sha256 = '0'.repeat(64) },
    data => { data.data.roundFour.summary.failClosed = false },
    data => { data.q47Workbench.currentDataAvailability.availableCount = 12 },
    data => { data.q47Workbench.currentUiSummary.presentPanelCount = 12 },
    data => { data.q47Workbench.fixtureState.account.equityUsdt = 999 },
    data => { data.q47Workbench.fixtureState.environment.realMoney = true },
    data => { data.q47Workbench.fixtureState.decisions.pop() },
    data => { data.q48AutoTrading.defaultEnvironment = 'shadow' },
    data => { data.q48AutoTrading.switchScenarios[1].decision.autoStarted = true },
    data => { data.q48AutoTrading.isolation.demoCanSendRealOrders = true },
    data => { data.q49StrategyDetail.orderTraceFixture.trace.payloadDigest = '0'.repeat(64) },
    data => { data.q49StrategyDetail.invalidTraceFixtures[0].rejected = false },
    data => { data.q49StrategyDetail.liveOrderEvidenceAvailable = true },
    data => { data.q50DecisionTrace.dynamicTextPolicy.fabricatedEventsAllowed = true },
    data => { data.q50DecisionTrace.decisionFixtures[1].trace.executionAllowed = true },
    data => { data.q50DecisionTrace.cachedRoundThreeDecisions[0].rawChecksAvailable = true },
    data => { data.q51ChartLayers.defaultEnabledLayers.pop() },
    data => { data.q51ChartLayers.matrix.layers[0].markers[0].price = -1 },
    data => { data.q51ChartLayers.matrix.layers[0].markers[0].evidenceRefs = [] },
    data => { data.q51ChartLayers.matrix.layers[5].markers[0].exchangeFill = true },
    data => { data.q51ChartLayers.supportResistanceDerivation.usesPlanTriggerOrInvalidAsZone = true },
    data => { data.q51ChartLayers.toggleFixture.custom.enabled.pop() },
    data => { data.q52IncomeCenter.fixture.principalUsdt = 500 },
    data => { data.q52IncomeCenter.modes.live.available = true },
    data => { data.q52IncomeCenter.fixture.calendar.pop() },
    data => { data.q52IncomeCenter.fixture.attribution.attributionResidualUsdt = 0.5 },
    data => { data.q52IncomeCenter.fixture.trades[0].netPnlUsdt = 99 },
    data => { data.q52IncomeCenter.cohortPolicy.rejectsMixedAccounts = false },
    data => { data.q52IncomeCenter.fixture.cohort.ok = false },
    data => { data.q52IncomeCenter.fixture.trades[0].environment = 'live' },
    data => { data.q53AiResearch.actualAiState.providerConfigured = true },
    data => { data.q53AiResearch.actualAiTasks.push({ taskId: 'fake' }) },
    data => { data.q53AiResearch.taskLedgerFixture['chain-of-thought'] = 'hidden' },
    data => { data.q53AiResearch.taskLedgerFixture.stages[0].status = 'running' },
    data => { data.q53AiResearch.taskDigestReproducible = false },
    data => { data.q53AiResearch.validationRejections.plannedWithFailedStage.rejected = false },
    data => { data.q53AiResearch.taskLedgerFixture.stages[1].completedAt = '2026-12-16T23:59:00Z' },
    data => { data.q53AiResearch.fixtureChronology.monotonicChronology = false },
    data => { data.q53AiResearch.fixtureChronology.stages[0].completedAt = '2026-12-17T00:00:01Z' },
    data => { data.q54OperatingReports.schedulerStarted = true },
    data => { data.q54OperatingReports.dailyReportFixture.window.endMillis += 1 },
    data => { data.q54OperatingReports.noTradeReportFixture.noTradeReason = null },
    data => { data.q54OperatingReports.requiredContentCoverage.fees = false },
    data => { data.q54OperatingReports.weeklyReportFixture.profitabilityReview.components.drawdown = true },
    data => { data.q54OperatingReports.weeklyReportFixture.profitabilityReview.reviewComplete = true },
    data => { data.q54OperatingReports.coveragePolicy.duplicateTradeIdsRejected = false },
    data => { data.q54OperatingReports.weeklyProfitabilityCompleteFixture.profitabilityReview.fullCosts.netTotalCostUsdt = 9 },
    data => { data.q54OperatingReports.profitabilityReviewPolicy.invalidProbe.reviewComplete = true },
    data => { data.q54OperatingReports.profitabilityReviewPolicy.outOfSampleBoundProbe.status = 'available' },
    data => { data.q54OperatingReports.weeklyProfitabilityCompleteFixture.profitabilityReview.outOfSample.withinPlausibilityBounds = false },
    data => { data.q54OperatingReports.weeklyProfitabilityCompleteFixture.profitabilityReview.outOfSample.capitalUsdt = 99999 },
    data => { data.q55Notifications.snapshot.externalAuthorized = true },
    data => { data.q55Notifications.redactionFixture.detailsRedacted.accountId = 'real-account' },
    data => { data.q55Notifications.snapshot.records[0].deliveredChannels = ['email'] },
    data => { data.q55Notifications.severityMap.leverage_mismatch = 'normal' },
    data => { data.q55Notifications.escalationFixture.toSeverity = 'normal' },
    data => { data.q55Notifications.outOfOrderTimestampFixture.lastSeenMonotonic = false },
    data => { data.q55Notifications.outOfOrderTimestampFixture.firstSeenAt = '2026-12-17T00:30:00Z' },
    data => { data.q55Notifications.sameTimestampConflictFixture.record.contentVersion = 1 },
    data => { data.q55Notifications.sameTimestampConflictFixture.olderContentIgnored = false },
    data => { data.q56RiskControls.previewFixtures.pause_open.executed = true },
    data => { data.q56RiskControls.actionMatrix.actionCount = 7 },
    data => { data.q56RiskControls.manualProtection.manualTouchedByAnyPreview = true },
    data => { data.q56RiskControls.finalStateFixtures.unknown.blocked = false },
    data => { data.q56RiskControls.previewFixtures.close_long_only.plannedCommands[2].reduceOnly = false },
    data => { data.q56RiskControls.closeAllCommandSequence.reverse() },
    data => { data.q56RiskControls.previewFixtures.close_all_strategies.ordersToCancel[0].status = 'live' },
    data => { data.q56RiskControls.snapshotPolicy.rechecksOnConfirmation = false },
    data => { data.q56RiskControls.accountIsolationFixture.allowed = true },
    data => { data.q56RiskControls.reconciliationEvidencePolicy.requiresUniqueOrderIds = false },
    data => { data.q56RiskControls.finalStateFixtures.verifiedCancelAllowedNewRisk.newRiskAllowed = false },
    data => { data.q56RiskControls.finalStateFixtures.invalidCloseCancelled.reasons = ['other'] },
    data => { data.q56RiskControls.reconciliationEvidencePolicy.requiresCancelFinallyCancelled = false },
    data => { data.q56RiskControls.previewFixtures.cancel_unfilled_open_orders.plannedCommands[0].previewFilledQuantity = 0.02 },
    data => { data.q56RiskControls.finalStateFixtures.latencyFillWithVerifiedRereconciliation.positionRiskReconciliationVerified = false },
    data => { data.q56RiskControls.finalStateFixtures.excessiveCancelFill.reasons = ['other'] },
    data => { data.q56RiskControls.reconciliationEvidencePolicy.requiresCancelQuantityConservation = false },
    data => { data.q57ServerHealth.actualSnapshot.overallStatus = 'HEALTHY' },
    data => { data.q57ServerHealth.actualSnapshot.checks[2].observedAtUtc = '2026-12-17T00:00:00Z' },
    data => { data.q57ServerHealth.healthFixtures.missingStatusAndEmptyValue.checks[8].status = 'HEALTHY' },
    data => { data.q57ServerHealth.actualSnapshot.staleFields.pop() },
    data => { data.q57ServerHealth.cachedEvidence.windowsAutoStartEnabled = true },
    data => { data.q58VisualSystem.browserAcceptanceVerified = true },
    data => { data.q58VisualSystem.matrix.checks[0].status = 'missing' },
    data => { data.q58VisualSystem.productionGaps.pop() },
    data => { data.summary.keyResults.networkCallCount = 2 },
    data => { data.summary.items.pop() },
    data => { data.summary.operationalCompliance = true },
  ]) {
    const data = liveReport()
    mutate(data)
    const html = await offline(data)
    assert.match(html, /role="alert"/, String(mutate))
    assert.doesNotMatch(html, /第五轮结论总览|Q47 统一交易工作台|Q58 全站视觉统一/, String(mutate))
  }
})

test('adversarial nested omissions fail closed without throwing', { skip: !hasReport }, async () => {
  for (const { name, mutate } of adversarialNestedMutations) {
    const data = liveReport()
    mutate(data)
    const html = await offline(data)
    assert.match(html, /role="alert"/, name)
    assert.doesNotMatch(html, /第五轮结论总览|Q47 统一交易工作台|Q58 全站视觉统一/, name)
  }
})

test('riskManualPositionsProtected requires exact summary and fixture agreement', { skip: !hasReport }, async () => {
  for (const value of ['unsafe', 0, null, false]) {
    const data = liveReport()
    data.summary.keyResults.riskManualPositionsProtected = value
    assert.equal(validRoundFiveReport(data), false, String(value))
    assert.equal(readOnlyReport(data, 'round-five'), false, String(value))
    const html = await offline(data)
    assert.match(html, /role="alert"/, String(value))
    assert.doesNotMatch(html, /第五轮结论总览|Q47 统一交易工作台/, String(value))
  }
  const valid = liveReport()
  valid.summary.keyResults.riskManualPositionsProtected = true
  assert.equal(validRoundFiveReport(valid), true)
  assert.equal(readOnlyReport(valid, 'round-five'), true)
  const html = await offline(valid)
  assert.doesNotMatch(html, /role="alert"/)
  assert.match(html, /Q47 统一交易工作台/)
})

test('shared round five validator handles the nested mutation sweep through route validation', { skip: !hasReport }, () => {
  const doc = liveReport()
  const entries = []
  function collect(value, path = '') {
    if (value === null || typeof value !== 'object') return
    if (Array.isArray(value)) {
      if (value.length) collect(value[0], `${path}[0]`)
      return
    }
    for (const [key, item] of Object.entries(value)) {
      const next = path ? `${path}.${key}` : key
      entries.push([next, value, key, item])
      collect(item, next)
    }
  }
  collect(doc)
  let checked = 0
  for (let offset = 0; offset < 9; offset += 1) {
    for (let index = offset; index < entries.length; index += 9) {
      const [path, parent, key, original] = entries[index]
      for (const action of ['delete', 'null']) {
        try {
          if (action === 'delete') delete parent[key]
          else parent[key] = null
          const route = readOnlyReport(doc, 'round-five')
          if (checked % 17 === 0) {
            assert.equal(route, validRoundFiveReport(doc), `${action}:${path}`)
          }
          checked += 1
        } finally {
          parent[key] = original
        }
      }
    }
  }
  assert(checked > 8000, `expected full sweep, got ${checked}`)
})

test('online round five uses its GET, removes stale results on errors and aborts on unmount', { skip: !hasReport }, async () => {
  let signal, forbidden = false, response = liveReport()
  const page = actions({ async get(path, options) {
    assert.equal(path, '/quant/research/round-five')
    signal = options.signal
    if (forbidden) throw { response: { status: 403 } }
    return { data: response }
  } })
  page.mount()
  await new Promise(resolve => setImmediate(resolve))
  assert.match(await page.html(), /统一交易工作台/)
  forbidden = true
  await page.button('重新读取').props.onClick()
  let denied = await page.html()
  assert.match(denied, /无权/)
  assert.doesNotMatch(denied, /统一交易工作台|第五轮结论总览/)
  forbidden = false
  for (const { name, mutate } of adversarialNestedMutations) {
    response = liveReport()
    mutate(response)
    await page.button('重新读取').props.onClick()
    denied = await page.html()
    assert.match(denied, /校验未通过/, name)
    assert.doesNotMatch(denied, /统一交易工作台|第五轮结论总览/, name)
  }
  page.unmount()
  assert.equal(signal.aborted, true)
})
