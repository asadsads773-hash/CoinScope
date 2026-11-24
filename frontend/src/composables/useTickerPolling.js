import { onBeforeUnmount, onMounted, unref, watch } from 'vue'
import { useMarketStore } from '../stores/market'
import { useCandleArchive } from './useCandleArchive'
import { useMarketMetrics } from './useMarketMetrics'

const FALLBACK_REFRESH_MS = 5000
const SNAPSHOT_REFRESH_MS = 30_000
const UI_UPDATE_MS = 200
const CONNECT_TIMEOUT_MS = 10_000
const WS_PATH = import.meta.env.VITE_OKX_WS_URL || '/okx-ws/ws/v5/public'
const WS_URL = /^wss?:\/\//i.test(WS_PATH)
  ? WS_PATH
  : `${window.location.protocol === 'https:' ? 'wss:' : 'ws:'}//${window.location.host}${WS_PATH.startsWith('/') ? WS_PATH : `/${WS_PATH}`}`

export function useTickerPolling(resolveInstIds) {
  const market = useMarketStore()
  let socket
  let restTimer
  let snapshotTimer
  let retryTimer
  let flushTimer
  let idleTimer
  let pongTimer
  let connectTimer
  let retryDelay = 1000
  let active = false
  let disposed = false
  const pendingTickers = new Map()

  function currentInstIds() {
    const value = typeof resolveInstIds === 'function' ? resolveInstIds() : unref(resolveInstIds)
    return [...new Set((value || []).map((instId) => instId.trim().toUpperCase()).filter(Boolean))]
  }

  useCandleArchive(currentInstIds)
  useMarketMetrics(currentInstIds)

  function refresh() {
    if (document.visibilityState === 'hidden' || market.loading) return
    const instIds = currentInstIds()
    if (instIds.length) void market.fetchTickers(instIds)
  }

  function clearHeartbeat() {
    window.clearTimeout(idleTimer)
    window.clearTimeout(pongTimer)
  }

  function scheduleHeartbeat(connection) {
    window.clearTimeout(idleTimer)
    idleTimer = window.setTimeout(() => {
      if (connection !== socket || connection.readyState !== WebSocket.OPEN) return
      connection.send('ping')
      pongTimer = window.setTimeout(() => connection.close(), 10000)
    }, 25000)
  }

  function scheduleFlush() {
    if (flushTimer || !pendingTickers.size) return
    flushTimer = window.setTimeout(() => {
      flushTimer = undefined
      let accepted = false
      for (const ticker of pendingTickers.values()) if (market.applyStreamTicker(ticker)) accepted = true
      pendingTickers.clear()
      if (accepted) {
        market.commitStreamUpdate()
        if (socket?.readyState === WebSocket.OPEN) {
          stopFallback()
          market.feedMode = 'websocket'
        }
      }
    }, UI_UPDATE_MS)
  }

  function startFallback() {
    if (!active || document.visibilityState === 'hidden' || restTimer) return
    market.feedMode = 'polling'
    refresh()
    restTimer = window.setInterval(refresh, FALLBACK_REFRESH_MS)
  }

  function stopFallback() {
    window.clearInterval(restTimer)
    restTimer = undefined
  }

  function closeSocket() {
    const connection = socket
    socket = undefined
    window.clearTimeout(connectTimer)
    connectTimer = undefined
    window.clearTimeout(flushTimer)
    flushTimer = undefined
    pendingTickers.clear()
    clearHeartbeat()
    if (connection && connection.readyState < WebSocket.CLOSING) connection.close()
  }

  function connect() {
    if (!active || disposed || document.visibilityState === 'hidden' || socket) return
    const instIds = currentInstIds()
    if (!instIds.length) return

    market.feedMode = 'connecting'
    let connection
    try {
      connection = new WebSocket(WS_URL)
    } catch {
      startFallback()
      scheduleReconnect()
      return
    }
    socket = connection
    startFallback()
    connectTimer = window.setTimeout(() => {
      if (connection === socket && connection.readyState === WebSocket.CONNECTING) connection.close()
    }, CONNECT_TIMEOUT_MS)

    connection.addEventListener('open', () => {
      if (connection !== socket) return
      retryDelay = 1000
      window.clearTimeout(connectTimer)
      connectTimer = undefined
      connection.send(JSON.stringify({
        op: 'subscribe',
        args: currentInstIds().map((instId) => ({ channel: 'tickers', instId })),
      }))
      scheduleHeartbeat(connection)
    })

    connection.addEventListener('message', (event) => {
      if (connection !== socket) return
      if (event.data === 'pong') {
        window.clearTimeout(pongTimer)
        scheduleHeartbeat(connection)
        return
      }
      scheduleHeartbeat(connection)
      try {
        const message = JSON.parse(event.data)
        if (message.event === 'error' || (message.event === 'subscribe' && message.code && message.code !== '0')) {
          connection.close()
          return
        }
        for (const ticker of message.data || []) pendingTickers.set(ticker.instId, ticker)
        scheduleFlush()
      } catch {
        // Ignore protocol messages that are not JSON payloads.
      }
    })

    connection.addEventListener('close', () => {
      if (connection !== socket) return
      socket = undefined
      window.clearTimeout(connectTimer)
      connectTimer = undefined
      window.clearTimeout(flushTimer)
      flushTimer = undefined
      pendingTickers.clear()
      clearHeartbeat()
      market.feedMode = 'polling'
      startFallback()
      scheduleReconnect()
    })

    connection.addEventListener('error', () => connection.close())
  }

  function scheduleReconnect() {
    if (!active || disposed || document.visibilityState === 'hidden' || retryTimer) return
    retryTimer = window.setTimeout(() => {
      retryTimer = undefined
      connect()
    }, retryDelay)
    retryDelay = Math.min(retryDelay * 2, 15000)
  }

  function restartSocket() {
    if (!active) return
    window.clearTimeout(retryTimer)
    retryTimer = undefined
    closeSocket()
    stopFallback()
    connect()
  }

  function onVisibilityChange() {
    if (document.visibilityState === 'hidden') {
      window.clearTimeout(retryTimer)
      retryTimer = undefined
      stopFallback()
      closeSocket()
      market.feedMode = 'connecting'
      return
    }
    refresh()
    connect()
  }

  const stopWatchingPairs = watch(
    () => currentInstIds().sort().join(','),
    () => {
      pendingTickers.clear()
      restartSocket()
      if (active) refresh()
    },
  )

  onMounted(() => {
    active = true
    refresh()
    connect()
    snapshotTimer = window.setInterval(() => {
      if (socket?.readyState === WebSocket.OPEN && !restTimer) refresh()
    }, SNAPSHOT_REFRESH_MS)
    document.addEventListener('visibilitychange', onVisibilityChange)
  })

  onBeforeUnmount(() => {
    disposed = true
    active = false
    stopWatchingPairs()
    window.clearInterval(restTimer)
    window.clearInterval(snapshotTimer)
    window.clearTimeout(retryTimer)
    window.clearTimeout(flushTimer)
    window.clearTimeout(idleTimer)
    window.clearTimeout(pongTimer)
    document.removeEventListener('visibilitychange', onVisibilityChange)
    closeSocket()
    pendingTickers.clear()
  })
}
