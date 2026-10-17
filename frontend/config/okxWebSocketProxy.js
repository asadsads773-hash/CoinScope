import { inspect } from 'node:util'
import { HttpsProxyAgent } from 'https-proxy-agent'

const invalidProxyMessage = 'OKX_WS_HTTP_PROXY must be an http:// or https:// proxy URL with a host, optional credentials and port, and no path, query or fragment.'
const redactedProxy = '[configured OKX WebSocket HTTP proxy]'

// The agent logs URL.href under DEBUG and emits it on its proxy event. Keep
// those representations private while retaining the URL fields used to connect.
class PrivateProxyUrl extends URL {
  get href() { return redactedProxy }
  toString() { return redactedProxy }
  toJSON() { return redactedProxy }
  [inspect.custom]() { return redactedProxy }
}

function parseHttpProxy(value) {
  if (value === undefined || value === '') return undefined

  try {
    // Validate the original input as well: URL normalizes whitespace, backslashes
    // and paths such as /private/.., which must not silently become valid config.
    if (typeof value !== 'string' || /[\s\u0000-\u001f\u007f\\]/u.test(value)
      || !/^https?:\/\/[^/?#]+\/?$/i.test(value)) throw new Error()

    const url = new PrivateProxyUrl(value)
    if (!['http:', 'https:'].includes(url.protocol) || !url.hostname
      || url.pathname !== '/' || url.search || url.hash
      || (url.port && Number(url.port) < 1)) throw new Error()

    const authority = value.replace(/^https?:\/\//i, '').replace(/\/$/, '')
    if (authority.split('@').length > 2 || authority.endsWith(':')) throw new Error()
    for (const encoded of [url.username, url.password]) {
      if (/[\u0000-\u001f\u007f]/u.test(decodeURIComponent(encoded))) throw new Error()
    }
    return url
  } catch {
    // Never attach the input or the original URL parsing error as a cause.
    throw new Error(invalidProxyMessage)
  }
}

export function createOkxWebSocketProxy({ target = 'wss://ws.okx.com', httpProxy } = {}) {
  const proxyUrl = parseHttpProxy(httpProxy)
  const agent = proxyUrl ? new HttpsProxyAgent(proxyUrl) : undefined
  if (agent) {
    // Vite's config debugger inspects the agent, and the agent's debugger inspects
    // its connect options. Redact complete URLs and credentials here; low-level
    // socket debug output can still include the proxy host and port.
    agent[inspect.custom] = () => redactedProxy
    agent.connectOpts[inspect.custom] = () => redactedProxy
  }

  return {
    target,
    changeOrigin: true,
    ws: true,
    secure: true,
    ...(agent ? { agent } : {}),
    rewrite: (path) => path.replace(/^\/okx-ws/, ''),
    configure(proxy) {
      // Runs before Vite's error listener. Low-level errors and proxy responses
      // may include connection details; only emit a fixed, actionable message.
      proxy.on('error', (error) => {
        error.message = 'OKX WebSocket upstream connection failed; check the upstream and OKX_WS_HTTP_PROXY settings.'
        error.stack = `Error: ${error.message}`
        delete error.cause
        error[inspect.custom] = () => error.stack
      })
    },
  }
}
