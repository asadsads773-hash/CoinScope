import { onBeforeUnmount, onMounted, watch } from 'vue'
import api from '../utils/api'
import { queueStreamCandles, streamCandleBars } from '../utils/streamArchive'
import { isValidInstrument } from '../utils/instruments'
import { useMarketStore } from '../stores/market'

const PUBLIC_PATH = import.meta.env.VITE_OKX_WS_URL || '/okx-ws/ws/v5/public'
const CANDLE_PATH = import.meta.env.VITE_OKX_CANDLE_WS_URL || PUBLIC_PATH.replace(/\/public\/?$/, '/business')
const WS_URL = /^wss?:\/\//i.test(CANDLE_PATH) ? CANDLE_PATH
  : `${window.location.protocol === 'https:' ? 'wss:' : 'ws:'}//${window.location.host}${CANDLE_PATH.startsWith('/') ? CANDLE_PATH : `/${CANDLE_PATH}`}`

export function useCandleArchive(resolveInstIds) {
  const market = useMarketStore()
  let socket
  let active = false
  let retryTimer
  let heartbeatTimer
  let pongTimer
  let fallbackTimer
  let fallbackController
  let fallbackRunning = false
  let retryDelay = 1000
  let generation = 0

  const instIds = () => resolveInstIds().filter(isValidInstrument)

  function clearHeartbeat() {
    window.clearTimeout(heartbeatTimer)
    window.clearTimeout(pongTimer)
  }

  function heartbeat(connection) {
    window.clearTimeout(heartbeatTimer)
    heartbeatTimer = window.setTimeout(() => {
      if (socket !== connection || connection.readyState !== WebSocket.OPEN) return
      connection.send('ping')
      pongTimer = window.setTimeout(() => connection.close(), 10_000)
    }, 25_000)
  }

  async function refreshRecentCandles() {
    if (!active || document.visibilityState === 'hidden' || fallbackRunning) return
    const requestGeneration = generation
    const controller = new AbortController()
    fallbackController = controller
    fallbackRunning = true
    try {
      for (const instId of instIds()) {
        for (const bar of streamCandleBars) {
          if (!active || requestGeneration !== generation || socket?.readyState === WebSocket.OPEN) return
          try {
            // The backend persists these official REST candles itself.
            const response = await api.get(`/crypto/${encodeURIComponent(instId)}/history/page`, {
              params: { bar, limit: 2 }, signal: controller.signal,
            })
            if (!active || requestGeneration !== generation || controller.signal.aborted) return
            market.applyRestCandles(instId, bar, response.data?.candles)
          } catch (error) {
            if (error.code === 'ERR_CANCELED') return
          }
        }
      }
    } finally {
      if (fallbackController === controller) {
        fallbackRunning = false
        fallbackController = undefined
      }
    }
  }

  function startFallback() {
    if (!active || document.visibilityState === 'hidden' || fallbackTimer) return
    fallbackTimer = window.setInterval(refreshRecentCandles, 15_000)
    void refreshRecentCandles()
  }

  function stopFallback() {
    window.clearInterval(fallbackTimer)
    fallbackTimer = undefined
    fallbackController?.abort()
    fallbackController = undefined
    fallbackRunning = false
  }

  function reconnect() {
    if (!active || document.visibilityState === 'hidden' || retryTimer) return
    retryTimer = window.setTimeout(() => { retryTimer = undefined; connect() }, retryDelay)
    retryDelay = Math.min(retryDelay * 2, 15_000)
  }

  function connect() {
    if (!active || socket || document.visibilityState === 'hidden' || !instIds().length) return
    let connection
    try { connection = new WebSocket(WS_URL) }
    catch { startFallback(); reconnect(); return }
    socket = connection
    connection.addEventListener('open', () => {
      if (socket !== connection) return
      retryDelay = 1000
      stopFallback()
      connection.send(JSON.stringify({ op: 'subscribe', args: instIds().flatMap(instId => streamCandleBars.map(bar => ({ channel: `candle${bar}`, instId }))) }))
      heartbeat(connection)
    })
    connection.addEventListener('message', event => {
      if (socket !== connection) return
      if (event.data === 'pong') { window.clearTimeout(pongTimer); heartbeat(connection); return }
      heartbeat(connection)
      try {
        const message = JSON.parse(event.data)
        if (message.event === 'error') { connection.close(); return }
        const instId = message.arg?.instId
        const bar = message.arg?.channel?.replace(/^candle/, '')
        if (!instIds().includes(instId) || !streamCandleBars.includes(bar) || !Array.isArray(message.data)) return
        queueStreamCandles(instId, bar, message.data)
        for (const row of message.data) market.applyStreamCandle(instId, bar, row)
      } catch { /* Ignore protocol messages. */ }
    })
    connection.addEventListener('close', () => {
      if (socket !== connection) return
      socket = undefined
      clearHeartbeat()
      startFallback()
      reconnect()
    })
    connection.addEventListener('error', () => connection.close())
    // A stalled connection must not prevent the REST saving fallback.
    startFallback()
  }

  function stopConnections() {
    generation += 1
    window.clearTimeout(retryTimer)
    retryTimer = undefined
    stopFallback()
    clearHeartbeat()
    const connection = socket
    socket = undefined
    if (connection && connection.readyState < WebSocket.CLOSING) connection.close()
  }

  function onVisibilityChange() {
    stopConnections()
    if (document.visibilityState !== 'hidden') connect()
  }

  watch(() => instIds().sort().join(','), () => {
    if (!active) return
    stopConnections()
    connect()
  })
  onMounted(() => {
    active = true
    connect()
    document.addEventListener('visibilitychange', onVisibilityChange)
  })
  onBeforeUnmount(() => {
    active = false
    stopConnections()
    document.removeEventListener('visibilitychange', onVisibilityChange)
  })
}
