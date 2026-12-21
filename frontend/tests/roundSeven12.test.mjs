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
  readOnlyReport, reportPath as apiReportPath, roundReportRoute, roundSevenFile,
} from '../config/roundOne.js'
import * as roundSevenValidator from '../config/roundSeven.js'

const source = name => readFileSync(new URL('../src/' + name, import.meta.url), 'utf8')
const reportFile = new URL('../../output/v12-local/round-seven.json', import.meta.url)
const hasReport = existsSync(reportFile)
const liveReport = () => JSON.parse(readFileSync(reportFile, 'utf8'))
const { validRoundSevenReport } = roundSevenValidator

const forgedMutations = [
  ['mode live', data => { data.mode = 'live' }],
  ['production acceptance', data => { data.productionAcceptance = true }],
  ['migration verification', data => { data.summary.productionMigrationVerified = true }],
  ['real trading authorization', data => { data.realTradingAuthorized = true }],
  ['promotion', data => { data.promotion = true }],
  ['permission true', data => { data.permissions.migrationExecution = true }],
  ['archive mutation permission', data => { data.permissions.archiveMutation = true }],
  ['permission missing', data => { delete data.permissions.server }],
  ['trusted signer forged', data => {
    data.data.fixtureTrustedSignerIds.push('untrusted-signer')
  }],
  ['trusted root signer forged', data => {
    data.data.fixtureTrustedRootSignerIds.push('untrusted-root')
  }],
  ['expected archive root signer forged', data => {
    data.data.fixtureExpectedArchiveRootSigner = 'untrusted-root'
  }],
  ['expected archive root digest forged', data => {
    data.data.fixtureExpectedArchiveRootDigest = '7'.repeat(64)
  }],
  ['expected gate account forged', data => {
    data.data.fixtureExpectedGateEvidence.accountId = 'other-account'
  }],
  ['expected gate ledger forged', data => {
    data.data.fixtureExpectedGateEvidence.shadowLedgerFingerprint = '1'.repeat(64)
  }],
  ['expected gate source fingerprint forged', data => {
    data.data.fixtureExpectedGateEvidence.sourceFingerprints.deployment = '2'.repeat(64)
  }],
  ['expected gate source forged', data => {
    data.data.fixtureExpectedGateEvidence.sources.deployment = 'offline-fixture:other'
  }],
  ['server verified true', data => { data.serverVerification.verified = true }],
  ['server current forged', data => { data.serverVerification.current = { healthy: true } }],
  ['network attempted', data => { data.data.networkAccessAttempted = true }],
  ['migration attempted', data => { data.data.migrationExecutionAttempted = true }],
  ['server attempt', data => { data.data.serverAccessAttempted = true }],
  ['missing expected account', data => { data.data.expectedAccountIds.pop() }],
  ['summary executed migration', data => { data.summary.migrationActionsExecuted = 1 }],
  ['summary archive mutation', data => { data.summary.archiveMutations = 1 }],
  ['summary gate count', data => { data.summary.currentServerGateCount = 1 }],
  ['scenario failed', data => { data.scenarios[0].passed = false }],
  ['scenario expected changed', data => { data.scenarios[0].actual = false }],
  ['scenario removed', data => { data.scenarios.pop() }],
  ['blocker removed', data => { data.blockers.pop() }],
  ['blocker status changed', data => { data.blockers[0].status = 'VERIFIED' }],
  ['evidence supports server', data => {
    data.evidenceRegistry[0].supportsServerAcceptance = true
  }],
  ['evidence level changed', data => { data.evidenceRegistry[1].level = 'L3_SERVER_CURRENT' }],
  ['fixture check count changed', data => { data.evidenceRegistry[1].checks = 21 }],
  ['q71 status', data => {
    data.q71Migration.status = 'verified_and_executed'
  }],
  ['q71 decision', data => {
    data.q71Migration.productionDecision = 'EXECUTE'
  }],
  ['gate current status forged', data => {
    data.q71Migration.fourGates.currentStatus.deployment = 'VALID'
  }],
  ['gate fresh forged stale', data => {
    data.q71Migration.fourGates.fixtureReceipts.deployment.observedAt -= 400_000
  }],
  ['gate expired', data => {
    data.q71Migration.fourGates.fixtureReceipts.riskControl.validUntil = data.data.asOfMs
  }],
  ['gate account mismatch', data => {
    data.q71Migration.fourGates.fixtureReceipts.dataIntegrity.accountId = 'wrong'
  }],
  ['gate signature invalid', data => {
    data.q71Migration.fourGates.fixtureReceipts.deployment.signature = 'not-a-signature'
  }],
  ['gate signing algorithm forged', data => {
    data.q71Migration.fourGates.fixtureReceipts.deployment.signingAlgorithm = 'none'
  }],
  ['gate source fingerprint mismatch', data => {
    data.q71Migration.fourGates.fixtureReceipts.deployment.sourceFingerprint = '3'.repeat(64)
  }],
  ['gate source mismatch', data => {
    data.q71Migration.fourGates.fixtureReceipts.deployment.source = 'offline-fixture:other'
  }],
  ['gate auditor untrusted', data => {
    data.q71Migration.fourGates.fixtureReceipts.deployment.auditor = 'unknown-auditor'
  }],
  ['gate hash mismatch', data => {
    data.q71Migration.fourGates.fixtureReceipts.ledgerConsistency.observedHash = 'a'.repeat(64)
  }],
  ['gate removed', data => {
    delete data.q71Migration.fourGates.currentStatus.riskControl
  }],
  ['fixture plan blocks production writes', data => {
    data.q71Migration.fixturePlan.allowMigrationWrites = false
  }],
  ['phase executed in production', data => {
    data.q71Migration.orderedPhases[3].productionStatus = 'EXECUTED'
  }],
  ['phase order swapped', data => {
    ;[data.q71Migration.orderedPhases[3], data.q71Migration.orderedPhases[4]] =
      [data.q71Migration.orderedPhases[4], data.q71Migration.orderedPhases[3]]
  }],
  ['phase evidence kind forged', data => {
    data.q71Migration.orderedPhases[0].evidenceKind = 'wrongContext'
  }],
  ['phase fixture evidence digest forged', data => {
    data.q71Migration.orderedPhases[1].fixtureEvidenceDigest = '8'.repeat(64)
  }],
  ['old writers externally executed', data => {
    data.q71Migration.stopOldWriters.externalExecution = true
  }],
  ['old writer still allowed after stop', data => {
    data.q71Migration.stopOldWriters.plannedWriters[0].writeEnabledAfter = true
  }],
  ['legacy runtime still active', data => {
    data.q71Migration.legacyRuntimeFixture[0].writeEnabled = true
  }],
  ['archive current verified forged', data => {
    data.q71Migration.archiveManifest.currentArchiveVerified = true
  }],
  ['archive current status forged', data => {
    data.q71Migration.archiveManifest.currentArchiveStatus = 'VERIFIED'
  }],
  ['archive identity removed', data => {
    data.q71Migration.archiveManifest.expectedIdentities.pop()
  }],
  ['archive observed digest mismatch', data => {
    data.q71Migration.archiveManifest.fixtureObservedDigest = 'b'.repeat(64)
  }],
  ['archive integrity invalid', data => {
    data.q71Migration.archiveManifest.fixtureIntegrityValid = false
  }],
  ['archive history count forged', data => {
    data.q71Migration.archiveManifest.fixtureAccountHistoryCount = 6
  }],
  ['archive history required field removed', data => {
    data.q71Migration.archiveManifest.accountHistoryRequiredFields.pop()
  }],
  ['archive root signer forged', data => {
    data.q71Migration.archiveManifest.fixtureRootSigner = 'unknown-root'
  }],
  ['archive root signature forged', data => {
    data.q71Migration.archiveManifest.fixtureRootSignature = 'bad-signature'
  }],
  ['archive root signed forged', data => {
    data.q71Migration.archiveManifest.fixtureRootSigned = false
  }],
  ['archive frozen after observed', data => {
    data.q71Migration.archiveManifest.fixtureFrozenAt =
      data.q71Migration.archiveManifest.fixtureObservedAt
  }],
  ['unified writer count forged', data => {
    data.q71Migration.unifiedShadow.currentActiveWriterCount = 1
  }],
  ['unified writer status forged', data => {
    data.q71Migration.unifiedShadow.currentStatus = 'VALID'
  }],
  ['unified fixture writer count two', data => {
    data.q71Migration.unifiedShadow.fixtureActiveWriterCount = 2
  }],
  ['unified fixture writerCount two', data => {
    data.q71Migration.unifiedShadow.fixtureAfter.writerCount = 2
  }],
  ['pre-migration shadow account forged', data => {
    data.q71Migration.unifiedShadow.fixtureBefore.accountId = 'other-shadow'
  }],
  ['pre-migration shadow environment forged', data => {
    data.q71Migration.unifiedShadow.fixtureBefore.environment = 'real'
  }],
  ['pre-migration shadow capital forged', data => {
    data.q71Migration.unifiedShadow.fixtureBefore.initialCapital = 1000
  }],
  ['pre-migration shadow paused', data => {
    data.q71Migration.unifiedShadow.fixtureBefore.paused = true
  }],
  ['pre-migration shadow stale', data => {
    data.q71Migration.unifiedShadow.fixtureBefore.observedAt -= 400_000
  }],
  ['archive service writable', data => {
    data.q71Migration.archiveServicesFixture[0].writeEnabled = true
  }],
  ['observer not readonly', data => {
    data.q71Migration.archiveServicesFixture[0].readOnly = false
  }],
  ['monitor not readonly', data => {
    data.q71Migration.archiveServicesFixture[1].readOnly = false
  }],
  ['disposition removed', data => {
    data.q71Migration.dispositions.pop()
  }],
  ['disposition changed', data => {
    data.q71Migration.dispositions[0].disposition = 'research_benchmark'
  }],
  ['disposition label mismatch', data => {
    data.q71Migration.dispositions[0].label = 'wrong'
  }],
  ['disposition account path duplicated', data => {
    data.q71Migration.dispositions[1].relativePath =
      data.q71Migration.dispositions[0].relativePath
  }],
  ['disposition artifact type forged', data => {
    data.q71Migration.dispositions[0].artifactType = 'plan'
  }],
  ['disposition record active writer', data => {
    data.q71Migration.fixtureDispositionRecords[0].writeEnabled = true
  }],
  ['disposition record history discarded', data => {
    data.q71Migration.fixtureDispositionRecords[0].preservedHistory = false
  }],
  ['disposition record digest mismatch', data => {
    data.q71Migration.fixtureDispositionRecords[1].archiveDigest = 'c'.repeat(64)
  }],
  ['completion receipt invalid', data => {
    data.q71Migration.receiptAndGuards.completionFixtureValid = false
  }],
  ['current completion receipt forged', data => {
    data.q71Migration.receiptAndGuards.currentCompletionReceipt = {}
  }],
  ['current guard forged', data => {
    data.q71Migration.receiptAndGuards.currentGuardStatus = 'HEALTHY'
  }],
  ['guard writes allowed', data => {
    data.q71Migration.receiptAndGuards.guardFixture.writesAllowed = true
  }],
  ['guard archive mismatch', data => {
    data.q71Migration.receiptAndGuards.guardFixture.archiveDigest = 'd'.repeat(64)
  }],
  ['guard runtime mismatch', data => {
    data.q71Migration.receiptAndGuards.guardFixture.runtimeDigest = 'e'.repeat(64)
  }],
  ['completion executed actions', data => {
    data.q71Migration.receiptAndGuards.completionFixture.executedActions = 1
  }],
  ['completion signer forged', data => {
    data.q71Migration.receiptAndGuards.completionFixture.signer = 'unknown-signer'
  }],
  ['completion signing algorithm forged', data => {
    data.q71Migration.receiptAndGuards.completionFixture.signingAlgorithm = 'none'
  }],
  ['completion signature forged', data => {
    data.q71Migration.receiptAndGuards.completionFixture.signature = 'bad-signature'
  }],
  ['completion not fixture', data => {
    data.q71Migration.receiptAndGuards.completionFixture.offlineFixture = false
  }],
  ['completion missing receipt digest', data => {
    delete data.q71Migration.receiptAndGuards.completionFixture.receiptDigest
  }],
  ['completion phase missing', data => {
    data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts.pop()
  }],
  ['completion phase reordered', data => {
    ;[data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[0],
      data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[1]] =
      [data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[1],
        data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[0]]
  }],
  ['completion gate digest mismatch', data => {
    data.q71Migration.receiptAndGuards.completionFixture.gateReceiptDigests.deployment = 'f'.repeat(64)
  }],
  ['completion phase timestamp overlap', data => {
    data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[1].startedAt =
      data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[0].startedAt
  }],
  ['completion phase evidence kind forged', data => {
    data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[3].evidenceKind =
      'wrongContext'
  }],
  ['completion phase evidence digest forged', data => {
    data.q71Migration.receiptAndGuards.completionFixture.phaseReceipts[5].evidenceDigest =
      '9'.repeat(64)
  }],
  ['idempotency execute', data => {
    data.q71Migration.receiptAndGuards.idempotency.sameCompletedReceipt = 'EXECUTE'
  }],
  ['idempotency writes replay', data => {
    data.q71Migration.receiptAndGuards.idempotency.writesOnReplay = true
  }],
  ['fixture context digest invalid', data => {
    data.q71Migration.fixtureContextDigest = 'not-a-digest'
  }],
]

function compile(name) {
  const { descriptor } = parse(source(name))
  const { content } = compileScript(descriptor, { id: 'round-seven-test', inlineTemplate: true })
  const scope = {}
  const script = content.replace(/import\s*\{([^}]+)\}\s*from\s*['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [named, alias] = spec.trim().split(/\s+as\s+/)
      scope[alias || named] = Vue[named]
    }
    return ''
  }).replace(/^import .*$/gm, '').replace('export default', 'globalThis.view =')
  return bindings => {
    const context = { ...scope, ...roundSevenValidator, AbortController, ...bindings }
    vm.runInNewContext(script, context)
    return context.view
  }
}

const seventh = compile('components/RoundSeven12.vue')
const research = compile('views/QuantResearchView.vue')

function nodeText(node) {
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(nodeText).join('')
  return node?.children == null ? '' : nodeText(node.children)
}

function actions(api, props = {}) {
  let mount
  let unmount
  const component = seventh({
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
  return {
    mount, unmount, buttons,
    html: () => renderToString(render()),
    button(text) {
      return buttons().find(button =>
        nodeText(button.children).replace(/\s+/g, ' ').trim().includes(text))
    },
  }
}

async function offline(data) {
  return renderToString(Vue.createSSRApp(seventh({ api: {} }), { offlineReport: data }))
}

test('legacy round seven link renders the unified decision page', async () => {
  const stub = () => Vue.h('div')
  const component = research({
    authSession: Vue.ref({ user: { canTrade: true, accountId: 'test' } }),
    useRoute: () => ({ query: { tab: 'round-seven' } }), useRouter: () => ({}),
    history: JSON.parse(source('research-history.json')),
    defineAsyncComponent: loader => () => Vue.h('div', 'legacy component must not mount'),
    StructureTrial: stub, UnifiedAccount: stub, ResearchMonitor: stub, FactorResearch: stub,
    CandidatePanel: stub, RoundFive12: stub, RoundSix12: stub, RoundSeven12: stub,
  })
  const html = await renderToString(Vue.createSSRApp(component))
  assert.match(html, /多空决策/)
  assert.match(html, /所有研究能力已融合到多空决策/)
  assert.doesNotMatch(html, /RoundSeven12\.vue|下载只读归档 JSON/)
  assert.match(
    readFileSync(new URL('../Dockerfile', import.meta.url), 'utf8'),
    /COPY config\/\*\.js \.\/config\//,
  )
})

test('round seven uses the shared fail-closed validator and authenticated route', {
  skip: !hasReport,
}, async t => {
  assert.match(roundSevenFile.replaceAll('\\', '/'), /output\/v12-local\/round-seven\.json$/)
  assert.equal(apiReportPath('/api/quant/research/round-seven?refresh=1'), 'round-seven')
  assert.equal(apiReportPath('/api/quant/research/round-seven-extra'), undefined)
  const doc = liveReport()
  assert.equal(validRoundSevenReport(doc), true)
  assert.equal(readOnlyReport(doc, 'round-seven'), true)

  for (const [name, mutate] of forgedMutations) {
    const unsafe = liveReport()
    mutate(unsafe)
    assert.equal(validRoundSevenReport(unsafe), false, name)
    assert.equal(readOnlyReport(unsafe, 'round-seven'), false, name)
  }

  const dir = await mkdtemp(join(tmpdir(), 'round-seven-'))
  t.after(() => rm(dir, { recursive: true, force: true }))
  const seventhFile = join(dir, 'round-seven.json')
  await writeFile(seventhFile, JSON.stringify(doc))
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
    join(dir, 'four.json'), join(dir, 'five.json'), join(dir, 'six.json'), seventhFile,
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
  const url = `http://127.0.0.1:${server.address().port}/api/quant/research/round-seven?refresh=1`
  assert.equal((await fetch(url, { method: 'POST' })).status, 405)
  assert.equal(authRequests, 0)
  const allowed = await fetch(url, { headers: { cookie: 'COINSCOPE_SESSION=test' } })
  assert.equal(allowed.status, 200)
  assert.equal(allowed.headers.get('cache-control'), 'no-store')
  assert.deepEqual(await allowed.json(), doc)
  assert.deepEqual(received, { url: '/api/system/health', cookie: 'COINSCOPE_SESSION=test' })

  const forged = liveReport()
  forged.serverVerification.verified = true
  await writeFile(seventhFile, JSON.stringify(forged))
  assert.equal((await fetch(url)).status, 503)
  await writeFile(seventhFile, JSON.stringify(doc))
  authStatus = 403
  assert.equal((await fetch(url)).status, 403)
})

test('round seven offline page renders Q71 migration truthfully without action controls', {
  skip: !hasReport,
}, async () => {
  const report = liveReport()
  const html = await offline(report)
  for (const label of [
    'Q71', '四道切换门禁', '部署验证', '数据完整性', '风险控制', '账本一致性',
    '迁移阶段与状态转换', '停止全部旧写入者', '只运行唯一 200 USDT 统一影子写入者',
    '预期归档清单与夹具实际差异', '八项旧账户与计划处置',
    '完成回执、只读守卫与重复迁移幂等', 'HOLD', 'HOLD_MANUAL_REVIEW',
    '夹具可信签名者', 'hmac-sha256', '切换前完整预检',
    'local-fixture-archive-root', '7 账户 + 1 旧 4H 计划', '夹具动作数',
  ]) assert(html.includes(label), label)
  assert.match(html, /当前服务器迁移 UNKNOWN/)
  assert.match(html, /L3 SERVER CURRENT = 0/)
  assert.match(html, /permissions 全部 false/)
  assert.match(html, /productionAttempt|productionAcceptance false/)
  assert.match(html, /没有一键重新迁移/)
  assert.match(html, /当前 0 \/ 4 · 全部 UNKNOWN/)
  assert.match(html, /当前完成回执缺失 · 当前守卫 UNKNOWN/)
  assert.doesNotMatch(html, /<form\b/i)
  assert.doesNotMatch(html, /<button\b/i)

  const unsafe = liveReport()
  unsafe.q71Migration.fourGates.currentStatus.deployment = 'VALID'
  const rejected = await offline(unsafe)
  assert.match(rejected, /role="alert"/)
  assert.doesNotMatch(rejected, /HOLD|四道切换门禁/)
})

test('round seven online mode uses GET, clears stale data and aborts on unmount', {
  skip: !hasReport,
}, async () => {
  let signal
  let forbidden = false
  let response = liveReport()
  const page = actions({
    async get(path, options) {
      assert.equal(path, '/quant/research/round-seven')
      signal = options.signal
      if (forbidden) throw { response: { status: 403 } }
      return { data: response }
    },
  })
  page.mount()
  await new Promise(resolve => setImmediate(resolve))
  assert.match(await page.html(), /四道切换门禁/)
  assert.equal(page.buttons().length, 1)

  forbidden = true
  await page.button('重新读取').props.onClick()
  const denied = await page.html()
  assert.match(denied, /无权/)
  assert.doesNotMatch(denied, /四道切换门禁|HOLD_MANUAL_REVIEW/)

  forbidden = false
  response = liveReport()
  response.serverVerification.verified = true
  await page.button('重新读取').props.onClick()
  const forged = await page.html()
  assert.match(forged, /严格校验未通过/)
  assert.doesNotMatch(forged, /四道切换门禁/)

  response = liveReport()
  await page.button('重新读取').props.onClick()
  assert.match(await page.html(), /四道切换门禁/)
  page.unmount()
  assert.equal(signal.aborted, true)
})

test('shared round seven validator handles sampled nested deletion/null mutations', {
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
  for (let offset = 0; offset < 29; offset += 1) {
    for (let index = offset; index < entries.length; index += 29) {
      const [path, parent, key, original] = entries[index]
      for (const action of ['delete', 'null']) {
        try {
          if (action === 'delete') delete parent[key]
          else parent[key] = null
          assert.equal(readOnlyReport(doc, 'round-seven'), validRoundSevenReport(doc), `${action}:${path}`)
          checked += 1
        } finally {
          parent[key] = original
        }
      }
    }
  }
  assert(checked > 600, `expected a broad mutation sweep, got ${checked}`)
})
