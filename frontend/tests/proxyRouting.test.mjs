import assert from 'node:assert/strict'
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises'
import http from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import {
  createResearchProxyRoutes,
  isFactorScanPath,
  isResearchJobsPath,
  isResearchLifecyclePath,
  isResearchMonitorPath,
  isResearchStatusPath,
  isResearchTargetPath,
  FACTOR_SCAN_PROXY_PATTERN,
  RESEARCH_JOBS_PROXY_PATTERN,
  RESEARCH_LIFECYCLE_PROXY_PATTERN,
  RESEARCH_MONITOR_PROXY_PATTERN,
  RESEARCH_STATUS_PROXY_PATTERN,
} from '../config/proxyRoutes.js'
import { createProductionServer } from '../server.mjs'

const frontendRoot = fileURLToPath(new URL('..', import.meta.url))

async function listen(t, server) {
  const sockets = new Set()
  server.on('connection', socket => {
    sockets.add(socket)
    socket.on('close', () => sockets.delete(socket))
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  t.after(async () => {
    for (const socket of sockets) socket.destroy()
    await new Promise(resolve => server.close(resolve))
  })
  return server.address().port
}

async function targets(t, requests) {
  let releaseSecond
  const secondGate = new Promise(resolve => { releaseSecond = resolve })
  let streamClosed = false
  let markStreamClosed
  const closed = new Promise(resolve => { markStreamClosed = resolve })
  const java = http.createServer((request, response) => {
    let body = ''
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      requests.push({ target: 'JAVA', method: request.method, url: request.url, headers: request.headers, body })
      if (/^\/api\/quant\/research\/jobs\/job-sse\/events(?:\?|$)/.test(request.url || '')) {
        response.writeHead(200, {
          'Content-Type': 'text/event-stream',
          'Cache-Control': 'no-store',
          'X-Upstream': 'stream',
        })
        response.flushHeaders()
        response.write('id: 1\ndata: first\n\n')
        secondGate.then(() => {
          response.end('id: 2\ndata: second\n\n')
          streamClosed = true
          markStreamClosed()
        })
        return
      }
      response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
      response.end(JSON.stringify({ target: 'JAVA', path: request.url }))
    })
  })
  const research = http.createServer((request, response) => {
    let body = ''
    request.on('data', chunk => { body += chunk })
    request.on('end', () => {
      requests.push({ target: 'RESEARCH', method: request.method, url: request.url, headers: request.headers, body })
      response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
      response.end(JSON.stringify({ target: 'RESEARCH', path: request.url }))
    })
  })
  const javaPort = await listen(t, java)
  const researchPort = await listen(t, research)
  return {
    javaTarget: `http://127.0.0.1:${javaPort}`,
    researchTarget: `http://127.0.0.1:${researchPort}`,
    releaseSecond() { releaseSecond() },
    streamClosed() { return streamClosed },
    closed,
  }
}

async function routeRequests(base, requests, label) {
  const cases = [
    ['/api/quant/research/factor-scan/jobs', 'JAVA'],
    ['/api/quant/research/factor-scan/jobs/job-24', 'JAVA'],
    ['/api/quant/research/factor-scan/jobs/job-24/disable', 'JAVA'],
    ['/api/quant/research/factor-scan/schedule', 'JAVA'],
    ['/api/quant/research/jobs', 'JAVA'],
    ['/api/quant/research/jobs/job-1', 'JAVA'],
    ['/api/quant/research/jobs/job-1/events?after=4', 'JAVA'],
    ['/api/quant/research/lifecycle', 'JAVA'],
    ['/api/quant/research/lifecycle/version-1', 'JAVA'],
    ['/api/quant/research/status', 'JAVA'],
    ['/api/quant/research/future-subroute', 'RESEARCH'],
    ['/api/quant/research?refresh=1', 'RESEARCH'],
    ['/api/quant/factors/scan?instId=BTC-USDT-SWAP', 'RESEARCH'],
    ['/api/quant/live/instruments/BTC-USDT-SWAP', 'RESEARCH'],
    ['/api/crypto/watchlist', 'RESEARCH'],
    ['/api/crypto/BTC-USDT/candle-outlook', 'RESEARCH'],
    ['/api/health', 'JAVA'],
  ]
  const before = requests.length
  for (const [path, expected] of cases) {
    const response = await fetch(base + path, {
      headers: { 'X-Session-Account': 'account-a', cookie: 'site=local' },
    })
    assert.equal(response.status, 200, `${label} ${path}`)
    assert.equal((await response.json()).target, expected, `${label} ${path}`)
  }
  for (const request of requests.slice(before)) {
    assert.equal(request.headers['x-session-account'], 'account-a')
    assert.equal(request.headers.cookie, 'site=local')
  }
  const writeCount = requests.length
  const write = await fetch(base + '/api/quant/research/jobs/job-1/cancel', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-CSRF-TOKEN': 'fixture-csrf',
      'X-Session-Account': 'account-a',
    },
    body: '{"reason":"fixture"}',
  })
  assert.equal(write.status, 200)
  assert.equal((await write.json()).target, 'JAVA')
  assert.equal(requests.length, writeCount + 1)
  const posted = requests.at(-1)
  assert.equal(posted.method, 'POST')
  assert.equal(posted.url, '/api/quant/research/jobs/job-1/cancel')
  assert.equal(posted.body, '{"reason":"fixture"}')
  assert.equal(posted.headers['x-csrf-token'], 'fixture-csrf')

  const factorWriteCount = requests.length
  const factorWrite = await fetch(base + '/api/quant/research/factor-scan/jobs/job-24/cancel', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-Session-Account': 'account-a',
    },
    body: '{}',
  })
  assert.equal(factorWrite.status, 200)
  assert.equal((await factorWrite.json()).target, 'JAVA')
  assert.equal(requests.length, factorWriteCount + 1)
  assert.equal(requests.at(-1).url, '/api/quant/research/factor-scan/jobs/job-24/cancel')

  const lifecycleWriteCount = requests.length
  const lifecycleWrite = await fetch(base + '/api/quant/research/lifecycle/versions/version-1/transitions', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-CSRF-TOKEN': 'fixture-csrf',
      'X-Session-Account': 'account-a',
    },
    body: '{"requestId":"confirm-1"}',
  })
  assert.equal(lifecycleWrite.status, 200)
  assert.equal((await lifecycleWrite.json()).target, 'JAVA')
  assert.equal(requests.length, lifecycleWriteCount + 1)
  assert.equal(requests.at(-1).url, '/api/quant/research/lifecycle/versions/version-1/transitions')
}

async function assertIncrementalSSE(base, upstream, requests, label) {
  const before = requests.length
  const response = await fetch(base + '/api/quant/research/jobs/job-sse/events?after=4', {
    headers: {
      Accept: 'text/event-stream',
      'X-Session-Account': 'account-a',
      cookie: 'site=local',
    },
  })
  assert.equal(response.status, 200, label)
  assert.equal(response.headers.get('content-type'), 'text/event-stream')
  assert.equal(response.headers.get('x-upstream'), 'stream')
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  const first = await reader.read()
  assert.match(decoder.decode(first.value), /id: 1\ndata: first/)
  assert.equal(upstream.streamClosed(), false, `${label} must deliver first event before stream closes`)
  assert.equal(requests.length, before + 1, `${label} must not retry or duplicate the stream`)
  const streamed = requests.at(-1)
  assert.equal(streamed.url, '/api/quant/research/jobs/job-sse/events?after=4')
  assert.equal(streamed.headers.accept, 'text/event-stream')
  assert.equal(streamed.headers['x-session-account'], 'account-a')
  assert.equal(streamed.headers.cookie, 'site=local')
  upstream.releaseSecond()
  let rest = ''
  while (true) {
    const part = await reader.read()
    if (part.done) break
    rest += decoder.decode(part.value, { stream: true })
  }
  rest += decoder.decode()
  assert.match(rest, /id: 2\ndata: second/)
  await upstream.closed
  assert.equal(upstream.streamClosed(), true)
  assert.equal(requests.length, before + 1)
}

test('shared proxy classification sends research jobs to Java and preserves research routes', () => {
  const routes = createResearchProxyRoutes({
    apiTarget: 'http://java.fixture',
    researchTarget: 'http://research.fixture',
  })
  assert.deepEqual(Object.keys(routes), [
    FACTOR_SCAN_PROXY_PATTERN,
    RESEARCH_JOBS_PROXY_PATTERN,
    RESEARCH_MONITOR_PROXY_PATTERN,
    RESEARCH_LIFECYCLE_PROXY_PATTERN,
    RESEARCH_STATUS_PROXY_PATTERN,
    '/api/quant/research',
  ])
  assert.equal(routes[FACTOR_SCAN_PROXY_PATTERN].target, 'http://java.fixture')
  assert.equal(routes[RESEARCH_JOBS_PROXY_PATTERN].target, 'http://java.fixture')
  assert.equal(routes[RESEARCH_MONITOR_PROXY_PATTERN].target, 'http://java.fixture')
  assert.equal(routes[RESEARCH_MONITOR_PROXY_PATTERN].rewrite(), '/api/system/health')
  assert.equal(routes[RESEARCH_LIFECYCLE_PROXY_PATTERN].target, 'http://java.fixture')
  assert.equal(routes[RESEARCH_STATUS_PROXY_PATTERN].target, 'http://java.fixture')
  assert.equal(routes['/api/quant/research'].target, 'http://research.fixture')
  assert.equal(isFactorScanPath('/api/quant/research/factor-scan/jobs'), true)
  assert.equal(isFactorScanPath('/api/quant/research/factor-scan/jobs/job-24/enable'), true)
  assert.equal(isFactorScanPath('/api/quant/research/factor-scan/schedule?x=1'), true)
  assert.equal(isFactorScanPath('/api/quant/research/factor-scan-other'), false)
  assert.equal(isResearchTargetPath('/api/quant/research/factor-scan/jobs/job-24'), false)
  assert.equal(isResearchTargetPath('/api/quant/research/factor-scan/schedule'), false)
  assert.equal(isResearchJobsPath('/api/quant/research/jobs'), true)
  assert.equal(isResearchJobsPath('/api/quant/research/jobs/job-1/events?after=2'), true)
  assert.equal(isResearchJobsPath('/api/quant/research/jobs-other'), false)
  assert.equal(isResearchTargetPath('/api/quant/research/jobs/job-1/events'), false)
  assert.equal(isResearchMonitorPath('/api/quant/research/monitor?x=1'), true)
  assert.equal(isResearchTargetPath('/api/quant/research/monitor?x=1'), false)
  assert.equal(isResearchLifecyclePath('/api/quant/research/lifecycle'), true)
  assert.equal(isResearchLifecyclePath('/api/quant/research/lifecycle/version-1'), true)
  assert.equal(isResearchLifecyclePath('/api/quant/research/lifecycle-other'), false)
  assert.equal(isResearchTargetPath('/api/quant/research/lifecycle'), false)
  assert.equal(isResearchTargetPath('/api/quant/research/lifecycle/version-1'), false)
  assert.equal(isResearchStatusPath('/api/quant/research/status'), true)
  assert.equal(isResearchStatusPath('/api/quant/research/status-other'), false)
  assert.equal(isResearchTargetPath('/api/quant/research/status'), false)
  assert.equal(isResearchTargetPath('/api/quant/research'), true)
  assert.equal(isResearchTargetPath('/api/quant/research/round-one'), true)
  assert.equal(isResearchTargetPath('/api/quant/factors/scan?x=1'), true)
  assert.equal(isResearchTargetPath('/api/crypto/watchlist'), true)
  assert.equal(isResearchTargetPath('/api/health'), false)
})

test('actual Vite proxy routes jobs to Java and streams SSE incrementally', async t => {
  const requests = []
  const upstream = await targets(t, requests)
  const previousApi = process.env.VITE_API_PROXY_TARGET
  const previousResearch = process.env.VITE_RESEARCH_API_PROXY_TARGET
  process.env.VITE_API_PROXY_TARGET = upstream.javaTarget
  process.env.VITE_RESEARCH_API_PROXY_TARGET = upstream.researchTarget
  const errors = []
  let vite
  try {
    vite = await createServer({
      configFile: fileURLToPath(new URL('../vite.config.js', import.meta.url)),
      root: frontendRoot,
      envFile: false,
      customLogger: {
        info() {}, warn() {}, warnOnce() {}, error: message => errors.push(message),
        clearScreen() {}, hasErrorLogged: () => false, hasWarned: false,
      },
      server: { host: '127.0.0.1', port: 0, strictPort: false, watch: null },
    })
  } finally {
    if (previousApi === undefined) delete process.env.VITE_API_PROXY_TARGET
    else process.env.VITE_API_PROXY_TARGET = previousApi
    if (previousResearch === undefined) delete process.env.VITE_RESEARCH_API_PROXY_TARGET
    else process.env.VITE_RESEARCH_API_PROXY_TARGET = previousResearch
  }
  await vite.listen()
  t.after(() => vite.close())
  const base = `http://127.0.0.1:${vite.httpServer.address().port}`
  const routeNames = Object.keys(vite.config.server.proxy)
  assert.ok(routeNames.indexOf(FACTOR_SCAN_PROXY_PATTERN) < routeNames.indexOf('/api/quant/research'))
  assert.ok(routeNames.indexOf(RESEARCH_JOBS_PROXY_PATTERN) < routeNames.indexOf('/api/quant/research'))
  assert.ok(routeNames.indexOf(RESEARCH_LIFECYCLE_PROXY_PATTERN) < routeNames.indexOf('/api/quant/research'))
  await routeRequests(base, requests, 'vite')
  await assertIncrementalSSE(base, upstream, requests, 'vite')
  assert.deepEqual(errors, [])
})

test('production proxy routes jobs to Java and flushes SSE chunks incrementally', async t => {
  const requests = []
  const upstream = await targets(t, requests)
  const root = await mkdtemp(join(tmpdir(), 'coinscope-proxy-route-'))
  await mkdir(join(root, 'assets'))
  await writeFile(join(root, 'index.html'), '<html>fixture</html>')
  const app = createProductionServer({
    root,
    apiTarget: upstream.javaTarget,
    researchTarget: upstream.researchTarget,
    wsTarget: upstream.javaTarget.replace('http:', 'ws:'),
  })
  await new Promise(resolve => app.server.listen(0, '127.0.0.1', resolve))
  t.after(async () => {
    app.shutdown()
    await rm(root, { recursive: true, force: true })
  })
  const base = `http://127.0.0.1:${app.server.address().port}`
  await routeRequests(base, requests, 'production')
  await assertIncrementalSSE(base, upstream, requests, 'production')
})
