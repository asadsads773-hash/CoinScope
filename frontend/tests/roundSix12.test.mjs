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
  readOnlyReport, reportPath as apiReportPath, roundReportRoute, roundSixFile,
} from '../config/roundOne.js'
import * as roundSixValidator from '../config/roundSix.js'

const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')
const reportFile = new URL('../../output/v12-local/round-six.json', import.meta.url)
const hasReport = existsSync(reportFile)
const liveReport = () => JSON.parse(readFileSync(reportFile, 'utf8'))
const { validRoundSixReport } = roundSixValidator

const forgedMutations = [
  ['mode live', data => { data.mode = 'live' }],
  ['production acceptance', data => { data.productionAcceptance = true }],
  ['real trading authorization', data => { data.realTradingAuthorized = true }],
  ['promotion', data => { data.promotion = true }],
  ['summary production acceptance', data => { data.summary.productionAcceptance = true }],
  ['network access', data => { data.data.networkAccessAttempted = true }],
  ['server access', data => { data.data.serverAccessAttempted = true }],
  ['report time missing', data => { data.data.reportAsOf = null }],
  ['permission true', data => { data.permissions.orders = true }],
  ['permission missing', data => { delete data.permissions.server }],
  ['server verified true', data => { data.serverVerification.verified = true }],
  ['server current forged', data => {
    data.serverVerification.current = { status: 'HEALTHY' }
  }],
  ['evidence supports server', data => {
    data.evidenceRegistry[0].supportsServerAcceptance = true
  }],
  ['evidence kind mismatch', data => {
    data.evidenceRegistry[0].evidenceLevel = 'unverified'
    data.evidenceRegistry[0].evidenceKind = 'repository_source_evidence'
  }],
  ['readiness accepted gate', data => { data.readiness.acceptedGateCount = 1 }],
  ['readiness server verified', data => { data.readiness.gates[0].serverVerified = true }],
  ['readiness passed', data => { data.readiness.gates[0].passed = true }],
  ['readiness sparse gate', data => { delete data.readiness.gates[0] }],
  ['blocker resolved', data => { data.blockers[0].resolved = true }],
  ['blocker missing requirements', data => { data.blockers[0].requiredEvidence = null }],
  ['q59 server release', data => { data.q59StagedDelivery.gate.serverReleaseAllowed = true }],
  ['q59 stage server', data => { data.q59StagedDelivery.stages[0].serverStatus = 'PASS' }],
  ['q60 combined pnl', data => { data.q60UnifiedSimulation.pnlAggregation.additionAllowed = true }],
  ['q61 long term claim', data => {
    data.q61ProfitabilityGates.forwardReviewGate.longTermProfitVerified = true
  }],
  ['q61 historical pass', data => { data.q61ProfitabilityGates.historicalGate.passed = true }],
  ['q62 merged acceptance', data => { data.q62SeparateAcceptance.productionAccepted = true }],
  ['q63 real tier', data => { data.q63TieredSimulation.tiers[2].permissions.realOrder = true }],
  ['q64 second shadow', data => {
    data.q64SingleShadow.policy.maxRunningShadowAccounts = 2
  }],
  ['q65 deadline extended', data => {
    data.q65Lifecycle.policy.legacyDeadlineUtc = '2027-06-14T00:00:00Z'
  }],
  ['q66 concurrency', data => {
    data.q66ResourceScheduling.policy.heavyConcurrency = 2
  }],
  ['q67 deterministic fallback', data => {
    data.q67AiIsolation.deterministicFallback.aiRequiredForRules = true
  }],
  ['q68 fail open', data => { data.q68FaultRecovery.faultCases[0].failClosed = false }],
  ['q69 restore old db', data => {
    data.q69ReleaseRollback.rollbackPolicy.oldDatabaseRestoreAfterNewFillAllowed = true
  }],
  ['q70 server passed', data => {
    data.q70FinalAcceptance.matrix[0].criteria.serverDeploymentEvidence.passed = true
    data.q70FinalAcceptance.matrix[0].criteria.serverDeploymentEvidence.status = 'PASS'
  }],
  ['q70 accepted row', data => {
    data.q70FinalAcceptance.matrix[0].passedCriteria = 7
    data.q70FinalAcceptance.matrix[0].accepted = true
  }],
  ['q70 removed row', data => { data.q70FinalAcceptance.matrix.pop() }],
  ['q70 sparse cell', data => {
    delete data.q70FinalAcceptance.matrix[0].criteria.realImplementation
  }],
  ['q71 gate passed', data => { data.q71Migration.gates[0].passed = true }],
  ['q71 gate server', data => { data.q71Migration.gates[0].serverStatus = 'PASS' }],
  ['q71 removed disposition', data => { data.q71Migration.dispositions.pop() }],
  ['q71 current forged', data => { data.q71Migration.serverCurrent = { passed: true } }],
]

function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'round-six-test', inlineTemplate: true })
  const scope = {}
  const script = content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [named, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || named] = Vue[named]
    }
    return ''
  }).replace(/^import .*$/gm, '').replace('export default', 'globalThis.view =')
  return bindings => {
    const context = { ...scope, ...roundSixValidator, AbortController, ...bindings }
    vm.runInNewContext(script, context)
    return context.view
  }
}

const sixth = compile('components/RoundSix12.vue')
const research = compile('views/QuantResearchView.vue')

function nodeText(node) {
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(nodeText).join('')
  return node?.children == null ? '' : nodeText(node.children)
}

function actions(api, props = {}) {
  let mount
  let unmount
  const component = sixth({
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
  const selects = () => nodes('select')
  const inputs = () => nodes('input')
  return {
    mount, unmount, buttons, selects, inputs,
    html: () => renderToString(render()),
    button(text) {
      return buttons().find(button =>
        nodeText(button.children).replace(/\s+/g, ' ').trim().includes(text))
    },
  }
}

async function offline(data) {
  return renderToString(Vue.createSSRApp(sixth({ api: {} }), { offlineReport: data }))
}

test('legacy round six link renders the unified decision page', async () => {
  const stub = () => Vue.h('div')
  const component = research({
    authSession: Vue.ref({ user: { canTrade: true, accountId: 'test' } }),
    useRoute: () => ({ query: { tab: 'round-six' } }), useRouter: () => ({}),
    history: JSON.parse(source('research-history.json')),
    defineAsyncComponent: loader => () => Vue.h('div', 'legacy component must not mount'),
    StructureTrial: stub, UnifiedAccount: stub, ResearchMonitor: stub, FactorResearch: stub,
    CandidatePanel: stub, RoundFive12: stub, RoundSix12: stub,
  })
  const html = await renderToString(Vue.createSSRApp(component))
  assert.match(html, /多空决策/)
  assert.match(html, /所有研究能力已融合到多空决策/)
  assert.doesNotMatch(html, /RoundSix12\.vue|下载只读归档 JSON/)
  assert.match(
    readFileSync(new URL('../Dockerfile', import.meta.url), 'utf8'),
    /COPY config\/\*\.js \.\/config\//,
  )
})

test('round six uses the shared fail-closed validator and authenticated route', {
  skip: !hasReport,
}, async t => {
  assert.match(roundSixFile.replaceAll('\\', '/'), /output\/v12-local\/round-six\.json$/)
  assert.equal(apiReportPath('/api/quant/research/round-six?refresh=1'), 'round-six')
  assert.equal(apiReportPath('/api/quant/research/round-six-extra'), undefined)
  const doc = liveReport()
  assert.equal(validRoundSixReport(doc), true)
  assert.equal(readOnlyReport(doc, 'round-six'), true)

  for (const [name, mutate] of forgedMutations) {
    const unsafe = liveReport()
    mutate(unsafe)
    assert.equal(validRoundSixReport(unsafe), false, name)
    assert.equal(readOnlyReport(unsafe, 'round-six'), false, name)
  }

  const dir = await mkdtemp(join(tmpdir(), 'round-six-'))
  t.after(() => rm(dir, { recursive: true, force: true }))
  const sixthFile = join(dir, 'round-six.json')
  await writeFile(sixthFile, JSON.stringify(doc))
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
  const target = `http://127.0.0.1:${auth.address().port}`
  const route = roundReportRoute(
    target, join(dir, 'one.json'), join(dir, 'two.json'), join(dir, 'three.json'),
    join(dir, 'four.json'), join(dir, 'five.json'), sixthFile,
  )
  const server = http.createServer((req, res) => route(req, res, () => {
    res.writeHead(404)
    res.end()
  })).listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(async () => {
    server.closeAllConnections()
    await new Promise(resolve => server.close(resolve))
  })
  const url = `http://127.0.0.1:${server.address().port}/api/quant/research/round-six?refresh=1`
  assert.equal((await fetch(url, { method: 'POST' })).status, 405)
  assert.equal(authRequests, 0)
  const allowed = await fetch(url, { headers: { cookie: 'COINSCOPE_SESSION=test' } })
  assert.equal(allowed.status, 200)
  assert.equal(allowed.headers.get('cache-control'), 'no-store')
  assert.deepEqual(await allowed.json(), doc)
  assert.deepEqual(received, { url: '/api/system/health', cookie: 'COINSCOPE_SESSION=test' })

  const forged = liveReport()
  forged.serverVerification.verified = true
  await writeFile(sixthFile, JSON.stringify(forged))
  const denied = await fetch(url)
  assert.equal(denied.status, 503)
  await writeFile(sixthFile, JSON.stringify(doc))
  authStatus = 403
  assert.equal((await fetch(url)).status, 403)
})

test('round six offline page renders Q59-Q71 truthfully without action controls', {
  skip: !hasReport,
}, async () => {
  const report = liveReport()
  const html = await offline(report)
  for (const label of [
    'Q59', 'Q60', 'Q61', 'Q62', 'Q63', 'Q64', 'Q65', 'Q66', 'Q67', 'Q68', 'Q69', 'Q70', 'Q71',
    '分阶段开发、测试及上线', '统一 200 USDT 模拟验证', '正式盈利验证门槛',
    '工程与盈利分开验收', '分级模拟权限', '只运行一个影子账户',
    'V12 独立生命周期', '资源分配与优先级保护', 'AI 自主改进与生产隔离',
    '异常保护与恢复', '生产发布与安全回滚', '最终开发验收清单',
    '旧影子停用时机、四项门槛与历史处理',
  ]) assert(html.includes(label), label)
  assert.match(html, /本地证据可审查/)
  assert.match(html, /生产验收 false/)
  assert.match(html, /permissions 全部 false/)
  assert.match(html, /L3 SERVER CURRENT = 0/)
  assert.match(html, /serverVerification\.verified = false/)
  assert.match(html, /serverVerification\.current = UNKNOWN/)
  assert.match(html, /PRODUCTION|NOT READY/)
  assert.match(html, /30 项 × 7 条/)
  assert.match(html, /当前服务器状态 UNKNOWN/)
  assert.doesNotMatch(html, /<form\b/i)
  assert.doesNotMatch(html, /<button\b/i)

  const unsafe = liveReport()
  unsafe.q70FinalAcceptance.matrix[0].criteria.serverDeploymentEvidence.passed = true
  unsafe.q70FinalAcceptance.matrix[0].criteria.serverDeploymentEvidence.status = 'PASS'
  const rejected = await offline(unsafe)
  assert.match(rejected, /role="alert"/)
  assert.doesNotMatch(rejected, /NOT READY|分阶段开发、测试及上线/)
})

test('round six online mode uses GET, clears stale data and aborts on unmount', {
  skip: !hasReport,
}, async () => {
  let signal
  let forbidden = false
  let response = liveReport()
  const page = actions({
    async get(path, options) {
      assert.equal(path, '/quant/research/round-six')
      signal = options.signal
      if (forbidden) throw { response: { status: 403 } }
      return { data: response }
    },
  })
  page.mount()
  await new Promise(resolve => setImmediate(resolve))
  assert.match(await page.html(), /分阶段开发、测试及上线/)
  assert.equal(page.inputs().length, 1)

  forbidden = true
  await page.button('重新读取').props.onClick()
  const denied = await page.html()
  assert.match(denied, /无权/)
  assert.doesNotMatch(denied, /分阶段开发、测试及上线|NOT READY/)

  forbidden = false
  response = liveReport()
  response.serverVerification.verified = true
  await page.button('重新读取').props.onClick()
  const forged = await page.html()
  assert.match(forged, /严格校验未通过/)
  assert.doesNotMatch(forged, /分阶段开发、测试及上线/)

  response = liveReport()
  await page.button('重新读取').props.onClick()
  assert.match(await page.html(), /分阶段开发、测试及上线/)
  page.unmount()
  assert.equal(signal.aborted, true)
})

test('shared round six validator handles sampled nested deletion/null mutations', {
  skip: !hasReport,
}, () => {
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
  for (let offset = 0; offset < 23; offset += 1) {
    for (let index = offset; index < entries.length; index += 23) {
      const [path, parent, key, original] = entries[index]
      for (const action of ['delete', 'null']) {
        try {
          if (action === 'delete') delete parent[key]
          else parent[key] = null
          assert.equal(readOnlyReport(doc, 'round-six'), validRoundSixReport(doc), `${action}:${path}`)
          checked += 1
        } finally {
          parent[key] = original
        }
      }
    }
  }
  assert(checked > 1000, `expected a broad mutation sweep, got ${checked}`)
})
