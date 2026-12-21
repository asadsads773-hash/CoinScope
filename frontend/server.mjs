import http from 'node:http'
import { isIP } from 'node:net'
import https from 'node:https'
import { readFile, stat } from 'node:fs/promises'
import { resolve, relative, extname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { createHash } from 'node:crypto'
import { promisify } from 'node:util'
import { gzip } from 'node:zlib'
import { createOkxWebSocketProxy } from './config/okxWebSocketProxy.js'
import { isResearchTargetPath } from './config/proxyRoutes.js'
import { reportPath, retiredAccountPath, roundReportRoute } from './config/roundOne.js'

const mime = { '.html':'text/html; charset=utf-8', '.js':'text/javascript; charset=utf-8', '.css':'text/css; charset=utf-8', '.svg':'image/svg+xml', '.png':'image/png', '.ico':'image/x-icon', '.woff2':'font/woff2', '.json':'application/json' }
const eventStreamPath = path => /^\/api\/quant\/research\/jobs\/[^/]+\/events(?:\?|$)/.test(path)
const contentSecurityPolicy = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'self' wss:; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'"
const compress = promisify(gzip)

async function readAsset(filename) {
  const data = await readFile(filename)
  return {
    data,
    gzip: data.length >= 1024 ? await compress(data) : null,
    etag: 'W/"' + createHash('sha256').update(data).digest('hex') + '"',
  }
}

/** Static production assets, streaming authenticated API proxy and public market WS. */
export function createProductionServer({
  roundOneFile,
  roundTwoFile,
  roundThreeFile,
  roundFourFile,
  roundFiveFile,
  roundSixFile,
  roundSevenFile,
  monitorFile = '/run/monitor10/monitor.json',
  root = resolve(fileURLToPath(new URL('./dist', import.meta.url))),
  apiTarget = process.env.VITE_API_PROXY_TARGET || 'http://localhost:8080',
  researchTarget = process.env.VITE_RESEARCH_API_PROXY_TARGET || apiTarget,
  wsTarget = process.env.VITE_OKX_WS_PROXY_TARGET || 'wss://ws.okx.com',
  wsProxy = process.env.OKX_WS_HTTP_PROXY,
  trustedProxy = process.env.COINSCOPE_TRUSTED_PROXY,
  publicHost = process.env.COINSCOPE_PUBLIC_HOST,
} = {}) {
  const api = new URL(apiTarget), research = new URL(researchTarget), websocket = new URL(wsTarget)
  if (![api, research].every(url => ['http:', 'https:'].includes(url.protocol))) throw new Error('Invalid API target protocol')
  if (websocket.protocol !== 'wss:' && !(websocket.protocol === 'ws:' && ['localhost','127.0.0.1','[::1]'].includes(websocket.hostname))) throw new Error('Market WebSocket target requires TLS')
  const wsAgent = createOkxWebSocketProxy({ target: wsTarget, httpProxy: wsProxy }).agent
  const httpAgent = new http.Agent({ keepAlive:true, maxSockets:64, maxFreeSockets:16 })
  const httpsAgent = new https.Agent({ keepAlive:true, maxSockets:64, maxFreeSockets:16 })
  const assets = new Map(), connections = new Set()
  const serveReport = roundReportRoute(
    api, roundOneFile, roundTwoFile, roundThreeFile, roundFourFile, roundFiveFile, roundSixFile,
    roundSevenFile,
  )
  const failure = response => {
    if (!response.headersSent) response.writeHead(502, { 'Content-Type':'application/problem+json', 'Cache-Control':'no-store' })
    response.end(JSON.stringify({ status:502, detail:'服务连接暂时不可用，请稍后重试。' }))
  }
  const server = http.createServer(async (request, response) => {
    response.setHeader('X-Content-Type-Options', 'nosniff')
    response.setHeader('X-Frame-Options', 'DENY')
    response.setHeader('Referrer-Policy', 'strict-origin-when-cross-origin')
    response.setHeader('Permissions-Policy', 'camera=(), microphone=(), geolocation=()')
    response.setHeader('Strict-Transport-Security', 'max-age=31536000; includeSubDomains')
    response.setHeader('Content-Security-Policy', contentSecurityPolicy)
    const path = request.url || '/'
    if (reportPath(path) || retiredAccountPath(path)) return serveReport(request, response)
    if (path === '/api' || path.startsWith('/api/')) {
      const target = isResearchTargetPath(path) ? research : api
      const eventStream = eventStreamPath(path)
      const transport = target.protocol === 'https:' ? https : http
      // Trust one explicitly configured HTTPS ingress only on loopback-published deployments.
      const peer = request.socket.remoteAddress
      const client = request.headers['x-forwarded-for']
      const fromEdge = trustedProxy && publicHost && peer === trustedProxy &&
        request.headers.host === publicHost && request.headers['x-forwarded-proto'] === 'https' &&
        typeof client === 'string' && isIP(client)
      const headers = { ...request.headers, host:target.host }
      for (const key of Object.keys(headers)) {
        if (key === 'forwarded' || key === 'x-real-ip' || key.startsWith('x-forwarded-')) delete headers[key]
      }
      headers['x-forwarded-for'] = fromEdge ? client : peer
      if (fromEdge) {
        headers.host = publicHost
        headers['x-forwarded-proto'] = 'https'
        headers['x-forwarded-port'] = '443'
      }
      const monitor = path === '/api/quant/research/monitor'
      if (monitor && request.method !== 'GET') { response.writeHead(405); response.end(); return }
      // Authorize through the existing operator-only controller. Never return the account body here.
      const upstream = transport.request(new URL(monitor ? '/api/system/health' : path, target), {
        method:request.method, headers,
        agent:target.protocol === 'https:' ? httpsAgent : httpAgent,
      }, async incoming => {
        if (monitor) {
          incoming.on('error', () => response.destroy())
          incoming.resume()
          response.setHeader('Cache-Control','no-store')
          if (incoming.statusCode !== 200 || !incoming.headers['content-type']?.startsWith('application/json')) {
            response.writeHead([401,403].includes(incoming.statusCode) ? incoming.statusCode : 503)
            response.end()
            return
          }
          try {
            const file = monitorFile
            if ((await stat(file)).size > 262144) throw Error()
            const raw = await readFile(file)
            if (JSON.parse(raw).version !== '10.6') throw Error()
            response.writeHead(200, {'Content-Type':'application/json'})
            response.end(raw)
          } catch { failure(response) }
          return
        }
        response.writeHead(incoming.statusCode, incoming.headers)
        if (eventStream) response.socket?.setNoDelay(true)
        response.flushHeaders()
        incoming.pipe(response)
        incoming.on('error', () => response.destroy())
      })
      // Never retry writes or cache private API responses.
      upstream.setTimeout(190000, () => upstream.destroy())
      upstream.on('error', () => failure(response))
      request.on('aborted', () => upstream.destroy())
      response.on('close', () => { if (!response.writableFinished) upstream.destroy() })
      request.pipe(upstream)
      return
    }
    if (!['GET', 'HEAD'].includes(request.method)) { response.writeHead(405, { Allow:'GET, HEAD' }); response.end(); return }
    try {
      const pathname = decodeURIComponent(new URL(path, 'http://localhost').pathname)
      if (pathname.includes('\0') || pathname.includes('\\') || pathname.split('/').some(part => part.startsWith('.'))) {
        response.writeHead(404); response.end(); return
      }
      let filename = resolve(root, '.' + pathname)
      if (relative(root, filename).startsWith('..')) { response.writeHead(404); response.end(); return }
      try { if (!(await stat(filename)).isFile()) throw new Error('directory') }
      catch {
        if (pathname.startsWith('/assets/') || extname(pathname)) {
          response.writeHead(404, { 'Cache-Control': 'no-store' }); response.end(); return
        }
        filename = resolve(root, 'index.html')
      }
      const immutable = pathname.startsWith('/assets/')
      let assetRequest = assets.get(filename)
      if (!assetRequest) {
        assetRequest = readAsset(filename)
        if (immutable) {
          assets.set(filename, assetRequest)
          assetRequest.catch(() => assets.delete(filename))
        }
      }
      const asset = await assetRequest
      const compressed = asset.gzip && (request.headers['accept-encoding'] || '').split(',').some(item => {
        const [name, ...parameters] = item.trim().split(';')
        const quality = parameters.find(value => value.trim().startsWith('q='))
        return name === 'gzip' && (!quality || Number(quality.trim().slice(2)) > 0)
      })
      const body = compressed ? asset.gzip : asset.data
      const headers = {
        'Content-Type':mime[extname(filename)] || 'application/octet-stream',
        'Cache-Control':immutable ? 'public, max-age=31536000, immutable' : 'no-cache',
        'ETag':asset.etag, 'Vary':'Accept-Encoding', 'X-Content-Type-Options':'nosniff',
        ...(compressed ? { 'Content-Encoding':'gzip' } : {}),
      }
      if (request.headers['if-none-match'] === asset.etag) { response.writeHead(304, headers); response.end(); return }
      response.writeHead(200, { ...headers, 'Content-Length':body.length })
      response.end(request.method === 'HEAD' ? undefined : body)
    } catch { if (!response.headersSent) response.writeHead(404); response.end() }
  })
  server.on('connection', socket => { connections.add(socket); socket.on('close', () => connections.delete(socket)) })
  server.on('upgrade', (request, socket, head) => {
    const path = (request.url || '').split('?')[0]
    if (!/^\/okx-ws\/ws\/v5\/(public|business)$/.test(path)) { socket.destroy(); return }
    const target = new URL(path.replace(/^\/okx-ws/, ''), websocket)
    target.protocol = websocket.protocol === 'wss:' ? 'https:' : 'http:'
    const transport = target.protocol === 'https:' ? https : http
    const headers = { ...request.headers, host:target.host }
    for (const key of ['cookie','authorization','x-csrf-token','x-session-account','x-paper-account']) delete headers[key]
    const upstream = transport.request(target, {
      headers, agent:wsAgent || (target.protocol === 'https:' ? httpsAgent : httpAgent),
    })
    upstream.setTimeout(15000, () => upstream.destroy())
    upstream.on('upgrade', (incoming, peer, upstreamHead) => {
      upstream.setTimeout(0)
      // Raw header pairs preserve duplicate protocol headers without combining them.
      let handshake = `HTTP/1.1 ${incoming.statusCode} ${incoming.statusMessage}\r\n`
      for (let i=0;i<incoming.rawHeaders.length;i+=2) handshake += `${incoming.rawHeaders[i]}: ${incoming.rawHeaders[i+1]}\r\n`
      socket.write(handshake+'\r\n')
      if (upstreamHead.length) socket.write(upstreamHead)
      if (head.length) peer.write(head)
      peer.pipe(socket); socket.pipe(peer)
      peer.on('error', () => socket.destroy()); socket.on('error', () => peer.destroy())
      peer.on('close', () => socket.destroy()); socket.on('close', () => peer.destroy())
    })
    upstream.on('response', response => { response.resume(); socket.destroy() })
    upstream.on('error', () => socket.destroy())
    socket.on('close', () => upstream.destroy())
    socket.on('error', () => upstream.destroy())
    upstream.end()
  })
  server.on('close', () => { httpAgent.destroy(); httpsAgent.destroy(); wsAgent?.destroy() })
  let draining = false
  return { server, shutdown(graceMs = 20000) {
    if (draining) return
    draining = true
    const drain = setTimeout(() => {
      for (const socket of connections) socket.destroy()
    }, graceMs)
    drain.unref()
    server.close(() => clearTimeout(drain))
  } }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const app = createProductionServer()
  app.server.listen(Number(process.env.PORT || 5173), '0.0.0.0', () => console.log('CoinScope production frontend ready'))
  process.once('SIGTERM', () => app.shutdown())
  process.once('SIGINT', () => app.shutdown())
}
