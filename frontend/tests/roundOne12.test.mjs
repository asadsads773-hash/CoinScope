import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'

// Compile the same Vue templates as the app. No remote server or account needed.
const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')
function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'round-one-test', inlineTemplate: true })
  const scope = {}
  const script = content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [name, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || name] = Vue[name]
    }
    return ''
  }).replace(/^import .*$/gm, '').replace('export default', 'globalThis.view =')
  return bindings => {
    const context = { ...scope, AbortController, ...bindings }
    vm.runInNewContext(script, context)
    return context.view
  }
}
const page = compile('views/QuantResearchView.vue')
const panel = compile('components/RoundOne12.vue')
const competition = compile('components/RoundTwo12.vue')
const day = 86400000
function fixture() {
  const split = Date.UTC(2026, 10, 1)
  const stats = { price: 0, fees: 0, slippage: 0, funding: 0, net: 0, market: 0, timing: 0, alpha: 0,
    benchmark: 0, excess: 0, dd: 0, tail: 0, rate: 0, usage: 0, trades: 0,
    capitalCosts: { 0: 0, 3: -0.493, 5: -0.822, 8: -1.315 } }
  const pool = { id: 'pool', label: '统一资金池', status: '等待', reason: '无合格候选',
    train: stats, test: stats, stress: stats }
  return {
    version: 'V12-round-one-1', mode: 'offline', capital: 200, source: '测试样本', runId: 'test-id',
    generatedAt: split + day * 31, from: split - day * 60, split, to: split + day * 30, bars: 540,
    permissions: { live: false, orders: false, aiOverride: false },
    decision: { promotion: false, selected: null, reason: '训练未过',
      signals: ['BTC','XAU','QQQ','SPY'].map(symbol => ({symbol, side: 0, reason: '跳过'})) },
    ranking: [{ ...pool, id: 'trend', label: '趋势', reason: '候选的归因', test: {
      ...stats, price: 1, market: 1, fees: 0.25, net: 0.75, excess: 0.75, trades: 1,
      capitalCosts: {0: .75, 3: .257, 5: -.072, 8: -.565} } }],
    capacity: [100,200,500,1000,5000,10000,50000].map(capital => ({capital, skipped: 0, ...stats})),
    budgets: [.05,.10,.15,.20,.30].map(budget => ({ budget, testDd: 0, annual: null,
      goals: [.10,.20,.30,.50,1].map(target => ({target, status: 'insufficient'})) })),
    activity: [], limitations: ['本地测试示例'], pool,
  }
}

for (const tab of ['round-one', 'round-two', 'round-three', 'round-four', 'round-five', 'round-six', 'round-seven']) test('legacy ' + tab + ' links resolve to the unified decision page', async () => {
  const stub = () => Vue.h('div')
  const view = page({
    authSession: Vue.ref({ user: { canTrade: true, accountId: 'test' } }),
    useRoute: () => ({ query: { tab } }), useRouter: () => ({}),
    history: JSON.parse(source('research-history.json')),
    defineAsyncComponent: loader => () => Vue.h('div', 'legacy component must not mount'),
    StructureTrial: stub, UnifiedAccount: stub, ResearchMonitor: stub, FactorResearch: stub,
    CandidatePanel: stub, RoundFive12: stub, RoundSix12: stub, RoundSeven12: stub,
  })
  const html = await renderToString(Vue.createSSRApp(view))
  assert.match(html, /多空决策/)
  assert.match(html, /所有研究能力已融合到多空决策/)
  assert.doesNotMatch(html, /Round(?:One|Two|Three|Four|Five|Six|Seven)12\.vue|第二轮 · 策略竞争|下载只读归档 JSON/)
})

async function offline(data) {
  const api = { get: () => assert.fail('unexpected fetch') }
  return renderToString(Vue.createSSRApp(panel({api}), {offlineReport: data}))
}
test('flat exposure keeps the full capital charge and short windows never claim annual targets', async () => {
  const report = fixture()
  report.budgets[0].annual = 0.6
  report.budgets[0].goals[0].status = 'met'
  report.budgets[1].testDd = 0.12
  const html = await offline(report)
  assert.match(html, /保持空仓/)
  assert.match(html, /此段没有成交/)
  assert.match(html, /-0\.822/)
  assert.match(html, /2026\/11\/01 08:00/)
  assert.equal(html.match(/>样本不足</g)?.length, 20)
  assert.equal(html.match(/>超回撤</g)?.length, 5)
  assert.doesNotMatch(html, /重新读取|>达到<|>60\.00%</)
})

test('malformed reports cannot show scores, dates or fabricated zero losses', async () => {
  for (const mutate of [
    d => { d.mode = 'live' }, d => { d.permissions.orders = true }, d => { d.permissions.aiOverride = true },
    d => { d.decision.promotion = true }, d => { d.pool.test.net = null }, d => { d.pool.test.price = 5 },
    d => { d.generatedAt = Number.MAX_VALUE }, d => { d.split = d.from }, d => { d.capacity.pop() },
    d => { d.budgets[1].goals = [] }, d => { d.decision.signals[0].symbol = 'SPY' },
    d => { d.ranking[0].id = 'pool' }, d => { delete d.pool.test.capitalCosts[5] },
  ]) {
    const data = fixture()
    mutate(data)
    const html = await offline(data)
    assert.match(html, /role="alert"/, String(mutate))
    assert.doesNotMatch(html, /验证段交易记录|净收益率|保持空仓/)
  }
})

function actions(api, props = {}, component = panel) {
  let mount, unmount
  const view = component({ api, onMounted: fn => { mount = fn }, onBeforeUnmount: fn => { unmount = fn } })
  const draw = view.setup(props, {expose(){}})
  const render = () => draw({}, [])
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

function roundTwo() {
  const { split, from, to, permissions, ranking } = fixture()
  const stats = { ...ranking[0].test, longNet: 1.05, shortNet: -.3, active: 1, windows: 5,
    withoutBest: -.12, riskInterval: [-.78, .55], riskExcess: -.08, sameSide: 1, directionExcess: -.25, fixedStress: .5 }
  const row = { key: 'test', name: '组合测试', frame: '4H', grade: 'C', reason: '未通过验证',
    group: '统一决策', train: stats, test: stats, stress: stats, delta: .75 }
  const symbols = ['BTC', 'XAU', 'QQQ', 'SPY']
  return { version: 'V12.2', mode: 'offline', permissions, promotion: false, capital: 200,
    start: from, split, end: to, id: 'competition-test', primary: '空仓', decision: '没有替换候选', notes: ['测试说明'],
    rows: [row, { ...row, key: 'other', name: '对照测试', reason: '对照原因' },
      { ...row, key: 'missing', name: '周线', frame: '1W', group: '多周期', grade: 'X', reason: '周线不足',
        train: null, test: null, stress: null, delta: null }],
    caps: { long: .35, short: .35, gross: .7, net: .25 },
    markets: symbols.map(symbol => ({ symbol, instrument: symbol + '-USDT-SWAP', unit: .01, lot: .01,
      minimum: .01, bars: 500, weekendBars: 100, quoteMedian: 8000, permission: '未核实' })),
    plans: symbols.map(symbol => ({ symbol, at: to, side: 0, trend: '上涨', volatility: '扩张', liquidity: '正常',
      crowding: '中性', risk: '暂停', pattern: '等待', trigger: null, invalid: null, target: null, correlation: .2 })),
    archive: { items: [{ name: '旧证据', finding: '旧结果', sample: '以前', limit: '限制', source: '旧文件' }] },
    sources: [{ name: '研究来源', url: 'https://example.org', note: '测试' }],
  }
}

test('offline competition switches groups and explanations without combining capital or inventing missing returns', async () => {
  const report = roundTwo()
  const page = actions({ get: () => assert.fail('unexpected fetch') }, { offlineReport: report }, competition)
  page.mount()
  const html = await page.html()
  assert.match(html, /未通过验证/)
  assert.match(html, /1\.050 \/ -0\.300/)
  assert.match(html, /1 \/ 5/)
  assert.match(html, /-0\.120/)
  assert.match(html, /-0\.780 至 0\.550/)
  assert.match(html, /1\.000 \/ -0\.250/)
  assert.match(html, /固定交易双倍成本/)
  assert.match(html, /旧证据/)
  assert.doesNotMatch(html, /重新读取|<form|实盘量化/)
  const select = label => page.buttons().find(b => b.children === label).props.onClick()
  select('对照测试')
  assert.match(await page.html(), /对照原因/)
  select('多周期')
  assert.match(await page.html(), /周线不足/)
  assert.doesNotMatch(await page.html(), /0\.750|对照原因|去最佳时段后净利/)
  select('统一决策')
  assert.match(await page.html(), /未通过验证/)
})

test('invalid competition reports cannot display returns or market plans', async () => {
  for (const mutate of [
    d => { d.permissions.live = true }, d => { d.promotion = true }, d => { d.capital = 500 },
    d => { d.rows[0].delta = 3 }, d => { d.rows[0].test.longNet = 2 }, d => { d.rows[0].test.active = 6 },
    d => { d.rows[0].test.sameSide = 3 }, d => { d.rows[0].holm = 2 },
    d => { d.rows[0].markets = [{ symbol:"BTC", net:100 }] },
    d => { d.rows[0].phases = [{ offset:0, net:99, passes:true }] },
    d => { d.rows[0].test.minimumBlocked = 2; d.rows[0].test.rejected = { '敞口已满':2 } },
    d => { d.rows[0].test.longTrades = 1; d.rows[0].test.shortTrades = 1 },
    d => { d.rows[0].grade = 'success' }, d => { d.rows[0].test.price = 4 }, d => { d.rows[1].key = d.rows[0].key },
    d => { d.markets[0].symbol = 'XAU' }, d => { d.plans[0].at++ }, d => { d.plans.pop() },
    d => { d.sources[0].url = 'file:///test' }, d => { d.caps.gross = 2 },
  ]) {
    const report = roundTwo()
    mutate(report)
    const html = await renderToString(Vue.createSSRApp(competition({}), { offlineReport: report }))
    assert.match(html, /role="alert"/, String(mutate))
    assert.doesNotMatch(html, /组合测试|0\.750|四市场状态/)
  }
})

test('competition uses its own GET and removes old profit if access is lost', async () => {
  let signal, forbidden = false
  const page = actions({ async get(path, options) {
    assert.equal(path, '/quant/research/round-two')
    signal = options.signal
    if (forbidden) throw { response: { status: 403 } }
    return { data: roundTwo() }
  } }, {}, competition)
  page.mount()
  await new Promise(resolve => setImmediate(resolve))
  assert.match(await page.html(), /0\.750/)
  forbidden = true
  await page.buttons()[0].props.onClick()
  const html = await page.html()
  assert.match(html, /无权/)
  assert.doesNotMatch(html, /0\.750|组合测试/)
  page.unmount()
  assert.equal(signal.aborted, true)
})

test('embedded report is fully offline and switching candidates updates attribution', async () => {
  let calls = 0
  const page = actions({get(){calls++}}, {offlineReport: fixture()})
  page.mount()
  assert.equal(calls, 0)
  assert.equal(page.buttons().length, 2)
  page.buttons()[1].props.onClick()
  assert.match(await page.html(), /候选的归因/)
  assert.match(await page.html(), /未附逐笔明细/)
  page.buttons()[0].props.onClick()
  assert.match(await page.html(), /无合格候选/)
})

test('choice changes the activity and displays scaled net and benchmark independently of unscaled profit', async () => {
  const data = fixture()
  const candidate = data.ranking[0]
  Object.assign(candidate.test, { riskNet: 0.5, riskBenchmark: 0.12, riskExcess: 0.38, riskInterval: [-1, 2.33] })
  candidate.activity = [{ symbol: 'XAU', entryAt: data.split, at: data.split + 12 * 3600000, side: -1,
    reason: '期限退出', strategy: '趋势', price: 1, funding: 0, fees: .25, slippage: 0, net: .75 }]
  const page = actions({}, {offlineReport: data})
  page.buttons()[1].props.onClick()
  const html = await page.html()
  assert.match(html, /0\.500 \/ 0\.120 \/ <b[^>]*>0\.380/)
  assert.match(html, /-1\.000 至 2\.330/)
  assert.match(html, /未校正多重筛选/)
  assert.match(html, /XAU · 空/)
  assert.match(html, /期限退出/)
  page.buttons()[0].props.onClick()
  assert.doesNotMatch(await page.html(), /期限退出|0\.380/)
  candidate.activity[0].entryAt--
  assert.match(await offline(data), /role="alert"/)
})

test('refresh cancels on unmount and hides old amounts after authorization, missing or invalid response', async () => {
  let signal, status
  const page = actions({ async get(path, options) {
    assert.equal(path, '/quant/research/round-one')
    signal = options.signal
    if (status) throw {response: {status}}
    return {data: status === null ? {} : fixture()}
  } })
  page.mount()
  await new Promise(resolve => setImmediate(resolve))
  assert.match(await page.html(), /-0\.822/)
  for (status of [403, 401, 404, 503, null]) {
    await page.buttons()[0].props.onClick()
    const html = await page.html()
    assert.match(html, status === 403 || status === 401 ? /无权/ : status ? /报告暂不可用/ : /校验未通过/)
    assert.doesNotMatch(html, /-0\.822/)
  }
  status = undefined
  await page.buttons()[0].props.onClick()
  assert.match(await page.html(), /保持空仓/)
  page.unmount()
  assert.equal(signal.aborted, true)
})
