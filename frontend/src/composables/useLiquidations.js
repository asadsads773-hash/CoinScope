import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { liquidationSocketUrl, mergeLiquidations, parseLiquidations } from '../utils/liquidations'

export function useLiquidations(resolveInstId) {
  const records = ref([])
  const status = ref('connecting')
  const error = ref('')
  const subscribedAt = ref(null)
  const lastReceivedAt = ref(null)
  let active = false
  let socket
  let retryTimer
  let connectTimer
  let heartbeatTimer
  let pongTimer
  let pruneTimer
  let retryDelay = 1000
  const path = import.meta.env.VITE_OKX_WS_URL || '/okx-ws/ws/v5/public'
  const url = liquidationSocketUrl(path, window.location)
  const available = () => active && document.visibilityState !== 'hidden'

  function clearTimers() {
    for (const timer of [retryTimer, connectTimer, heartbeatTimer, pongTimer]) window.clearTimeout(timer)
    retryTimer = connectTimer = heartbeatTimer = pongTimer = undefined
  }
  function close() {
    const connection = socket
    socket = undefined
    clearTimers()
    if (connection && connection.readyState < WebSocket.CLOSING) connection.close()
  }
  function reconnect() {
    if (!available() || retryTimer) return
    retryTimer = window.setTimeout(() => { retryTimer = undefined; connect() }, retryDelay)
    retryDelay = Math.min(retryDelay * 2, 30_000)
  }
  function heartbeat(connection) {
    window.clearTimeout(heartbeatTimer)
    heartbeatTimer = window.setTimeout(() => {
      if (connection !== socket || connection.readyState !== WebSocket.OPEN) return
      connection.send('ping')
      pongTimer = window.setTimeout(() => connection.close(), 10_000)
    }, 25_000)
  }
  function failed(connection, message) {
    if (connection !== socket) return
    status.value = 'disconnected'
    error.value = message
    connection.close()
  }
  function connect() {
    if (!available() || socket) return
    status.value = 'connecting'
    let connection
    try { connection = new WebSocket(url) }
    catch { status.value = 'disconnected'; error.value = '强平推送暂未连接，稍后自动重试。'; reconnect(); return }
    socket = connection
    // Wait for the subscription acknowledgement, not merely an open TCP connection.
    connectTimer = window.setTimeout(() => failed(connection, '强平频道订阅超时，正在重连。'), 12_000)
    connection.addEventListener('open', () => {
      if (connection !== socket || !available()) return
      connection.send(JSON.stringify({ op: 'subscribe', args: [{ channel: 'liquidation-orders', instType: 'SWAP' }] }))
      heartbeat(connection)
    })
    connection.addEventListener('message', event => {
      if (connection !== socket || !available()) return
      window.clearTimeout(pongTimer)
      heartbeat(connection)
      if (event.data === 'pong') return
      let message
      try { message = JSON.parse(event.data) } catch { return }
      if (message.event === 'error') { failed(connection, 'OKX 强平频道订阅失败，正在重连。'); return }
      if (message.arg?.channel !== 'liquidation-orders' || message.arg.instType !== 'SWAP') return
      if (message.event === 'subscribe') {
        if (message.code && message.code !== '0') { failed(connection, 'OKX 强平频道订阅失败，正在重连。'); return }
        window.clearTimeout(connectTimer)
        connectTimer = undefined
        retryDelay = 1000
        status.value = 'connected'
        error.value = ''
        subscribedAt.value = new Date().toISOString()
        return
      }
      if (status.value !== 'connected') return
      const incoming = parseLiquidations(message, resolveInstId())
      if (incoming.length) {
        records.value = mergeLiquidations(records.value, incoming)
        lastReceivedAt.value = new Date().toISOString()
      }
    })
    connection.addEventListener('close', () => {
      if (connection !== socket) return
      socket = undefined
      clearTimers()
      if (!available()) return
      status.value = 'disconnected'
      if (!error.value) error.value = '强平推送已断开，稍后自动重试。'
      reconnect()
    })
    connection.addEventListener('error', () => failed(connection, '强平推送暂不可用，正在重连。'))
  }
  function refresh() { if (!available()) return; close(); retryDelay = 1000; error.value = ''; connect() }
  const stopWatch = watch(resolveInstId, () => {
    close()
    records.value = []
    subscribedAt.value = lastReceivedAt.value = null
    error.value = ''
    if (available()) connect()
  }, { flush: 'sync' })
  function visibility() {
    close()
    if (document.visibilityState === 'hidden') status.value = 'paused'
    else { records.value = mergeLiquidations(records.value, []); connect() }
  }
  onMounted(() => {
    active = true
    connect()
    pruneTimer = window.setInterval(() => { records.value = mergeLiquidations(records.value, []) }, 30_000)
    document.addEventListener('visibilitychange', visibility)
  })
  onBeforeUnmount(() => {
    active = false
    stopWatch()
    close()
    window.clearInterval(pruneTimer)
    document.removeEventListener('visibilitychange', visibility)
  })
  return { records, status, error, subscribedAt, lastReceivedAt, refresh }
}
