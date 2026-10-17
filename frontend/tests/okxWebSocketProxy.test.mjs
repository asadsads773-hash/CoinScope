import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import http from 'node:http'
import https from 'node:https'
import net from 'node:net'
import { spawnSync } from 'node:child_process'
import { inspect } from 'node:util'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer, resolveConfig } from 'vite'
import { createOkxWebSocketProxy } from '../config/okxWebSocketProxy.js'

// Deliberately public, self-signed loopback fixtures; never used by the app.
const key = await readFile(new URL('./fixtures/okx-proxy-test-key.pem', import.meta.url))
const cert = await readFile(new URL('./fixtures/okx-proxy-test-cert.pem', import.meta.url))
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

function echoWebSocket(server, requests) {
  server.on('upgrade', (request, socket) => {
    requests.push({ path: request.url, authorization: request.headers['proxy-authorization'] })
    const accept = createHash('sha1').update(request.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64')
    socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ' + accept + '\r\n\r\n')
    const payload = Buffer.from('market-connected')
    socket.write(Buffer.concat([Buffer.from([0x81, payload.length]), payload]))
    socket.on('data', data => {
      // Echo a normal close frame so the browser client completes its handshake.
      if ((data[0] & 0x0f) === 8) socket.end(Buffer.from([0x88, 0]))
    })
    socket.on('error', () => {})
  })
}

function connectProxy(server, requests) {
  server.on('connect', (request, client, head) => {
    requests.push({ destination: request.url, authorization: request.headers['proxy-authorization'] })
    const destination = new URL('http://' + request.url)
    const upstream = net.connect(Number(destination.port), destination.hostname, () => {
      client.write('HTTP/1.1 200 Connection Established\r\n\r\n')
      if (head.length) upstream.write(head)
      client.pipe(upstream)
      upstream.pipe(client)
    })
    client.on('error', () => upstream.destroy())
    client.on('close', () => upstream.destroy())
    upstream.on('error', () => client.destroy())
    upstream.on('close', () => client.destroy())
  })
}

async function startVite(t, websocketOptions, apiTarget = 'http://127.0.0.1:1') {
  const errors = []
  const server = await createServer({
    configFile: false,
    envFile: false,
    root: frontendRoot,
    customLogger: { info() {}, warn() {}, warnOnce() {}, error: message => errors.push(message), clearScreen() {}, hasErrorLogged: () => false, hasWarned: false },
    server: {
      host: '127.0.0.1', port: 0, strictPort: false, watch: null,
      proxy: { '/api': { target: apiTarget, changeOrigin: true }, '/okx-ws': websocketOptions },
    },
  })
  await server.listen()
  t.after(() => server.close())
  return { port: server.httpServer.address().port, errors }
}

function websocketMessage(url) {
  return new Promise((resolve, reject) => {
    const socket = new WebSocket(url)
    const timer = setTimeout(() => { socket.close(); reject(new Error('WebSocket fixture timed out')) }, 5000)
    socket.addEventListener('message', event => { clearTimeout(timer); socket.close(); resolve(event.data) }, { once: true })
    socket.addEventListener('error', () => { clearTimeout(timer); reject(new Error('WebSocket connection rejected')) }, { once: true })
  })
}

test('empty proxy stays direct and the actual Vite configuration isolates the agent to OKX', async t => {
  for (const httpProxy of [undefined, '']) {
    const options = createOkxWebSocketProxy({ httpProxy })
    assert.equal('agent' in options, false)
    assert.equal(options.secure, true)
  }
  const requests = []
  const upstream = http.createServer()
  echoWebSocket(upstream, requests)
  const upstreamPort = await listen(t, upstream)
  const vite = await startVite(t, createOkxWebSocketProxy({ target: `ws://127.0.0.1:${upstreamPort}` }))
  assert.equal(await websocketMessage(`ws://127.0.0.1:${vite.port}/okx-ws/ws/v5/public`), 'market-connected')
  assert.equal(requests[0].path, '/ws/v5/public')

  const saved = process.env.OKX_WS_HTTP_PROXY
  process.env.OKX_WS_HTTP_PROXY = 'http://fixture-user:fixture-password@127.0.0.1:12345'
  try {
    const { default: config } = await import(`../vite.config.js?proxy-test=${Date.now()}`)
    for (const [path, options] of Object.entries(config.server.proxy)) {
      assert.equal('agent' in options, path === '/okx-ws', path)
    }
    const resolved = await resolveConfig({ ...config, configFile: false, envFile: false }, 'serve')
    assert.equal('OKX_WS_HTTP_PROXY' in resolved.env, false)
    assert.doesNotMatch(inspect(config, { depth: 10 }), /fixture-user|fixture-password|127\.0\.0\.1:12345/)
  } finally {
    if (saved === undefined) delete process.env.OKX_WS_HTTP_PROXY
    else process.env.OKX_WS_HTTP_PROXY = saved
  }
})

test('invalid proxy inputs fail without printing the supplied address or credentials', () => {
  for (const httpProxy of [
    'socks5://secret-user:secret-pass@proxy.invalid:1080', 'proxy.invalid:8080',
    'http://', 'http://proxy.invalid:0', 'http://proxy.invalid:65536',
    'http://proxy.invalid:', 'http://proxy.invalid/path', 'http://proxy.invalid/private/..',
    'http://proxy.invalid/?token=secret', 'http://proxy.invalid/#secret',
    'http://proxy.invalid\n', ' http://proxy.invalid', 'http://proxy.invalid\\private',
    'http://user:%XX@proxy.invalid', 'http://user:%0d%0a@proxy.invalid',
    'http://user:pass@extra@proxy.invalid',
  ]) {
    assert.throws(() => createOkxWebSocketProxy({ httpProxy }), error => {
      assert.match(error.message, /^OKX_WS_HTTP_PROXY must be/)
      assert.doesNotMatch(error.stack, /secret|proxy\.invalid|%XX|%0d/)
      assert.equal(error.cause, undefined)
      return true
    })
  }
  for (const httpProxy of ['http://127.0.0.1:7898', 'https://proxy.example:443/', 'http://[::1]:8080', 'http://user:pa%3Ass@proxy.example']) {
    assert.ok(createOkxWebSocketProxy({ httpProxy }).agent)
  }
})

test('Vite tunnels WSS over HTTP CONNECT with proxy-only authentication and keeps API requests direct', async t => {
  const upgrades = []
  const upstream = https.createServer({ key, cert })
  echoWebSocket(upstream, upgrades)
  const upstreamPort = await listen(t, upstream)
  const tunnels = []
  const proxy = http.createServer()
  connectProxy(proxy, tunnels)
  const proxyPort = await listen(t, proxy)
  let apiRequests = 0
  const api = http.createServer((_request, response) => { apiRequests++; response.end('api-direct') })
  const apiPort = await listen(t, api)
  const options = createOkxWebSocketProxy({ target: `wss://127.0.0.1:${upstreamPort}`, httpProxy: `http://fixture-user:pa%3Ass@127.0.0.1:${proxyPort}` })
  // Trust only this fixture certificate, retaining hostname and chain checks.
  options.agent.options.ca = cert
  const vite = await startVite(t, options, `http://127.0.0.1:${apiPort}`)
  assert.equal(await websocketMessage(`ws://127.0.0.1:${vite.port}/okx-ws/ws/v5/public?test=1`), 'market-connected')
  assert.deepEqual(tunnels, [{ destination: `127.0.0.1:${upstreamPort}`, authorization: 'Basic ' + Buffer.from('fixture-user:pa:ss').toString('base64') }])
  assert.deepEqual(upgrades, [{ path: '/ws/v5/public?test=1', authorization: undefined }])
  assert.equal(await (await fetch(`http://127.0.0.1:${vite.port}/api/health`)).text(), 'api-direct')
  assert.equal(apiRequests, 1)
  assert.equal(tunnels.length, 1)
  assert.deepEqual(vite.errors, [])
})

test('HTTPS proxy is supported and untrusted upstream certificates are rejected with safe errors', async t => {
  const upgrades = []
  const upstream = https.createServer({ key, cert })
  echoWebSocket(upstream, upgrades)
  const upstreamPort = await listen(t, upstream)
  const tunnels = []
  const proxy = https.createServer({ key, cert })
  connectProxy(proxy, tunnels)
  const proxyPort = await listen(t, proxy)
  const options = createOkxWebSocketProxy({ target: `wss://127.0.0.1:${upstreamPort}`, httpProxy: `https://fixture-user:fixture-password@127.0.0.1:${proxyPort}` })
  options.agent.connectOpts.ca = cert // Trust the proxy, but not the upstream.
  const vite = await startVite(t, options)
  await assert.rejects(websocketMessage(`ws://127.0.0.1:${vite.port}/okx-ws/ws/v5/public`), /rejected/)
  assert.equal(tunnels.length, 1)
  assert.equal(upgrades.length, 0)
  assert.match(vite.errors.join('\n'), /OKX WebSocket upstream connection failed/)
  assert.doesNotMatch(vite.errors.join('\n'), /fixture-user|fixture-password|127\.0\.0\.1/)
})

test('debug logging, inspection and connection errors do not expose the proxy URL', () => {
  const script = `
    import { inspect } from 'node:util';
    import { EventEmitter } from 'node:events';
    import { createOkxWebSocketProxy } from './config/okxWebSocketProxy.js';
    const options = createOkxWebSocketProxy({ httpProxy: 'http://private-user:private-password@private-proxy.example:12345' });
    console.log(inspect(options, { depth: 10 }));
    const proxy = new EventEmitter();
    options.configure(proxy);
    proxy.on('error', error => console.error(inspect(error)));
    proxy.emit('error', new Error('http://private-user:private-password@private-proxy.example:12345'));
  `
  const result = spawnSync(process.execPath, ['--input-type=module', '-e', script], {
    cwd: frontendRoot, encoding: 'utf8', env: { ...process.env, DEBUG: 'https-proxy-agent*' },
  })
  assert.equal(result.status, 0, result.stderr)
  assert.doesNotMatch(result.stdout + result.stderr, /private-user|private-password|private-proxy\.example|12345/)
})
