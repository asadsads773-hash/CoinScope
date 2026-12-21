import assert from 'node:assert/strict'
import http from 'node:http'
import {once} from 'node:events'
import {mkdir, writeFile} from 'node:fs/promises'
import {resolve} from 'node:path'
import {fileURLToPath} from 'node:url'
import {chromium} from 'playwright'
import {createProductionServer} from '../server.mjs'

const repositoryRoot = fileURLToPath(new URL('../..', import.meta.url))
const out = resolve(repositoryRoot, 'output/playwright/v12-30-ai')
const requestId = '11111111-1111-4111-8111-111111111111'
const cachedRequestId = '33333333-3333-4333-8333-333333333333'
const rejectedRequestId = '22222222-2222-4222-8222-222222222222'
let budgetDisabled = false
let testCalls = 0
const idempotencyKeys = []
const apiRequests = []

function budget() {
  return budgetDisabled
    ? {month:'2026-12',timezone:'UTC',currency:'USD',limitUsd:0,committedUsd:0,reservedUsd:0,
      availableUsd:0,maxCallCostUsd:0.25,maxCallerCostUsd:0.25,dailyLimitUsd:0,dailyCommittedUsd:0,
      paidCallsDisabled:true,overBudget:false,circuitOpen:false,circuitReason:null}
    : {month:'2026-12',timezone:'UTC',currency:'USD',limitUsd:1,committedUsd:0.2,reservedUsd:0,
      availableUsd:0.8,maxCallCostUsd:0.25,maxCallerCostUsd:0.25,dailyLimitUsd:1,dailyCommittedUsd:0.2,
      paidCallsDisabled:false,overBudget:false,circuitOpen:false,circuitReason:null}
}

function settings() {
  return {
    profiles:[{
      id:'profile-fixture',name:'Fixture',format:'chat',baseUrl:'https://provider.example.com/v1',
      model:'fixture-model',maxTokensField:'max_tokens',hasKey:true,revision:'revision-fixture',
      inputUsdPerMillion:1000,outputUsdPerMillion:2000,
    }],
    defaultProfileId:'profile-fixture',
    formats:[{id:'chat',label:'OpenAI 兼容 Chat Completions',defaultBaseUrl:'https://api.openai.com/v1'}],
    budget:budget(),
  }
}

function auditRecord({requestId: id=requestId,status='SUCCEEDED',costStatus='KNOWN',costUsd=0.2,
  resultPreview='safe analysis',errorCode=null}={}) {
  return {
    requestId:id,action:'TEST',actor:'operator',profileId:'profile-fixture',model:'fixture-model',
    providerFormat:'chat',inputDigest:'a'.repeat(64),inputPreview:'{"prompt":"[已脱敏]"}',
    redactions:2,inputBytes:42,status,cacheHit:false,degraded:false,errorCode,
    reservedUsd:0.2,committedUsd:costUsd??0.2,costUsd,costStatus,
    estimatedUsd:0.2,profileRevision:'revision-fixture',configDigest:'b'.repeat(64),recoveryState:'COMPLETED',
    costReason:costStatus==='UNKNOWN'?'供应商未返回可用 usage，费用按预留保守占用':null,
    usage:{inputTokens:100,outputTokens:50,totalTokens:150},resultPreview,
    sourceRequestId:null,createdAt:'2026-12-18T10:00:00Z',finishedAt:'2026-12-18T10:00:01Z',
  }
}

function json(response, value, status=200) {
  const body = Buffer.from(JSON.stringify(value))
  response.writeHead(status, {'Content-Type':'application/json; charset=utf-8','Content-Length':body.length})
  response.end(body)
}

const api = http.createServer(async (request, response) => {
  apiRequests.push(`${request.method} ${request.url}`)
  const address = new URL(request.url, 'http://fixture.local')
  if (address.pathname === '/api/auth/session') {
    return json(response, {user:{username:'local-test',accountId:'00000000-0000-0000-0000-000000000000',
      canTrade:true,canTradeDemo:true,readOnly:false},csrfToken:'test'})
  }
  if (address.pathname === '/api/system/llm' && request.method === 'GET') return json(response, settings())
  if (address.pathname === '/api/system/llm/requests' && request.method === 'GET') {
    const requested = address.searchParams.get('requestId')
    const cachedRecord = auditRecord({
      requestId:cachedRequestId,status:'CACHE_HIT',costStatus:'KNOWN',costUsd:0,
    })
    cachedRecord.cacheHit = true
    cachedRecord.sourceRequestId = requestId
    cachedRecord.usage = {inputTokens:0,outputTokens:0,totalTokens:0}
    const records = budgetDisabled
      ? [auditRecord({requestId:rejectedRequestId,status:'BUDGET_REJECTED',costStatus:'REJECTED',costUsd:null,
        resultPreview:null,errorCode:'PAID_BUDGET_DISABLED'})]
      : [cachedRecord, auditRecord()]
    return json(response, {
      requests:requested ? records.filter(item => item.requestId === requested) : records,
      budget:budget(),generatedAt:'2026-12-18T10:01:00Z',
    })
  }
  if (address.pathname === '/api/system/llm/redact-preview' && request.method === 'POST') {
    for await (const _chunk of request) { /* consume the local fixture request */ }
    return json(response, {
      preview:'{"prompt":"[已脱敏]"}',redactions:2,truncated:false,bytes:42,
      digest:'a'.repeat(64),ruleVersion:1,
    })
  }
  if (address.pathname === '/api/system/llm/test' && request.method === 'POST') {
    for await (const _chunk of request) { /* consume the local fixture request */ }
    testCalls++
    idempotencyKeys.push(request.headers['idempotency-key'])
    if (budgetDisabled) {
      return json(response, {
        status:429,title:'429 TOO_MANY_REQUESTS',
        detail:'付费 AI 调用已关闭：月度预算为 0。',code:'PAID_BUDGET_DISABLED',
        requestId:rejectedRequestId,callStatus:'BUDGET_REJECTED',retryable:false,
      }, 429)
    }
    if (testCalls >= 3) {
      return json(response, {
        model:'fixture-model',text:'safe analysis',requestId:cachedRequestId,status:'CACHE_HIT',
        cacheHit:true,degraded:false,replayed:false,sourceRequestId:requestId,
        usage:{inputTokens:0,outputTokens:0,totalTokens:0},
        cost:{currency:'USD',status:'ZERO',amountUsd:0},budget:budget(),
      })
    }
    return json(response, {
      model:'fixture-model',text:'safe analysis',requestId,status:'SUCCEEDED',
      cacheHit:false,degraded:false,replayed:testCalls > 1,
      usage:{inputTokens:100,outputTokens:50,totalTokens:150},
      cost:{currency:'USD',status:'KNOWN',amountUsd:0.2},budget:budget(),
    })
  }
  return json(response, {detail:'fixture route not found'}, 404)
})
api.listen(0, '127.0.0.1')
await once(api, 'listening')
const target = 'http://127.0.0.1:' + api.address().port
const app = createProductionServer({
  root:resolve(repositoryRoot, 'frontend/dist'),
  apiTarget:target,
  researchTarget:target,
  wsTarget:target.replace('http:', 'ws:'),
})
app.server.listen(0, '127.0.0.1')
await once(app.server, 'listening')
const url = 'http://127.0.0.1:' + app.server.address().port
await mkdir(out, {recursive:true})

let browser
try {
  browser = await chromium.launch(process.env.PLAYWRIGHT_EXECUTABLE_PATH
    ? {executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH}
    : {})
  const results = []
  for (const width of [1440, 390]) {
    budgetDisabled = false
    testCalls = 0
    idempotencyKeys.length = 0
    const page = await browser.newPage({viewport:{width,height:940}})
    page.setDefaultTimeout(9000)
    const errors = []
    page.on('pageerror', error => errors.push('pageerror ' + error.message))
    await page.route('**/*', route => {
      const address = new URL(route.request().url())
      if (!['http:','https:'].includes(address.protocol)) return route.continue()
      if (address.origin !== url) {
        errors.push('external ' + route.request().method() + ' ' + route.request().url())
        return route.abort()
      }
      return route.continue()
    })
    await page.goto(url + '/system/llm?requestId=' + requestId)
    await page.getByRole('heading', {name:'AI 服务'}).waitFor()
    await page.locator('.ai-budget').waitFor()
    assert.match(await page.locator('.ai-budget').innerText(), /US\$1\.00/)
    assert.match(await page.locator('.ai-audit').innerText(), new RegExp(requestId))
    assert.equal(await page.locator('.ai-audit-search input').inputValue(), requestId)

    await page.locator('textarea').fill('联系 alice@example.com apiKey=sk-live1234567890')
    await page.getByRole('button', {name:'脱敏预览'}).click()
    await page.locator('.ai-redaction pre').getByText('{"prompt":"[已脱敏]"}', {exact:true}).waitFor()
    const previewText = await page.locator('body').innerText()
    assert.equal(previewText.includes('alice@example.com'), false)
    assert.equal(previewText.includes('sk-live1234567890'), false)

    await page.getByRole('button', {name:'发送测试'}).click()
    await page.locator('.ai-reply').getByText('safe analysis', {exact:true}).waitFor()
    assert.match(await page.locator('.ai-evidence-grid').innerText(), /当前调用结果/)
    assert.match(await page.locator('.ai-evidence-grid').innerText(), /当次费用/)
    assert.match(await page.locator('.ai-evidence-grid').innerText(), new RegExp(requestId))
    assert.match(await page.locator('.ai-evidence-grid').innerText(), /US\$0\.20/)
    await page.getByRole('button', {name:'发送测试'}).click()
    await page.locator('.ai-evidence-grid').getByText('幂等回放', {exact:true}).waitFor()
    assert.equal(idempotencyKeys.length, 2)
    assert.equal(idempotencyKeys[0], idempotencyKeys[1])
    await page.getByRole('button', {name:'新请求'}).click()
    await page.getByRole('button', {name:'发送测试'}).click()
    await page.locator('.ai-cache-source').waitFor()
    assert.match(await page.locator('.ai-cache-source').innerText(), /旧缓存来源/)
    assert.match(await page.locator('.ai-cache-source').innerText(), new RegExp(requestId))
    assert.match(await page.locator('.ai-evidence-grid').innerText(), new RegExp(cachedRequestId))
    assert.match(await page.locator('.ai-evidence-grid').innerText(), /当次费用[\s\S]*未扣费/)
    assert.equal(idempotencyKeys.length, 3)
    assert.notEqual(idempotencyKeys[1], idempotencyKeys[2])
    assert.equal(await page.locator('.ai-audit-row').filter({hasText:cachedRequestId}).count() > 0, true)
    const screenshot = `ai-service-${width}.png`
    await page.screenshot({path:resolve(out, screenshot)})
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth), 0)

    budgetDisabled = true
    await page.reload()
    await page.locator('.ai-warning').waitFor()
    assert.match(await page.locator('.ai-budget').innerText(), /付费调用关闭/)
    await page.locator('textarea').fill('预算关闭时不得出网')
    await page.getByRole('button', {name:'脱敏预览'}).click()
    await page.locator('.ai-redaction pre').waitFor()
    await page.getByRole('button', {name:'发送测试'}).click()
    const alert = page.locator('.ai-error')
    await alert.waitFor()
    assert.match(await alert.innerText(), /PAID_BUDGET_DISABLED/)
    assert.match(await alert.innerText(), new RegExp(rejectedRequestId))
    assert.match(await page.locator('.ai-audit').innerText(), /BUDGET_REJECTED/)
    assert.deepEqual(errors, [])
    results.push({width, idempotencyKeys:[...idempotencyKeys], rejectedRequestId, requests:apiRequests.slice(-12)})
    await page.close()
  }
  await writeFile(resolve(out, 'results.json'),
    JSON.stringify({generatedAt:new Date().toISOString(), browserVersion:browser.version(), results}, null, 2) + '\n')
  console.log('V12 task 30 AI service browser checks passed')
} finally {
  await browser?.close()
  app.server.closeAllConnections()
  app.server.close()
  api.closeAllConnections()
  api.close()
}
