import { onBeforeUnmount, onMounted, ref, unref, watch } from 'vue'
import api from '../utils/api'

const REFRESH_MS = 60_000
const MAX_CONCURRENT = 2

/** Daily analysis has a slower cadence than the live quote feed. */
export function useTechnicalOutlooks(resolveInstIds) {
  const outlooks = ref({})
  const pending = new Map()
  let queue = []
  let generation = 0
  let active = false
  let timer

  function currentInstIds() {
    const value = typeof resolveInstIds === 'function' ? resolveInstIds() : unref(resolveInstIds)
    return [...new Set((value || []).filter(Boolean))]
  }

  function isCurrent(instId, requestGeneration, controller) {
    return active && generation === requestGeneration && pending.get(instId) === controller
  }

  async function request(instId) {
    const controller = new AbortController()
    const requestGeneration = generation
    pending.set(instId, controller)
    const previous = outlooks.value[instId]
    outlooks.value[instId] = { data: previous?.data || null, loading: true, error: '' }
    try {
      const { data } = await api.get(`/crypto/${encodeURIComponent(instId)}/technical-outlook`, {
        signal: controller.signal, timeout: 35_000,
      })
      if (!isCurrent(instId, requestGeneration, controller)) return
      if (!data || data.instId !== instId || data.timeframe !== '1D') {
        throw new Error('技术面数据不完整，请稍后重试。')
      }
      outlooks.value[instId] = { data, loading: false, error: '' }
    } catch (error) {
      if (!isCurrent(instId, requestGeneration, controller) || controller.signal.aborted) return
      const detail = error?.response?.data?.detail || error?.response?.data?.message || error?.message
      outlooks.value[instId] = {
        data: previous?.data || null, loading: false,
        error: detail && !/timeout|network error/i.test(detail)
          ? String(detail).replace(/okx/gi, '行情源') : '暂未取得日线分析，稍后自动重试。',
      }
    } finally {
      if (pending.get(instId) === controller) pending.delete(instId)
      if (active && requestGeneration === generation) pump()
    }
  }

  function pump() {
    if (!active || document.visibilityState === 'hidden') return
    while (pending.size < MAX_CONCURRENT && queue.length) {
      const instId = queue.shift()
      if (!pending.has(instId)) void request(instId)
    }
  }

  function refresh(instId) {
    if (!active || document.visibilityState === 'hidden') return
    const visible = currentInstIds()
    for (const id of instId ? visible.filter(id => id === instId) : visible) {
      if (!pending.has(id) && !queue.includes(id)) queue.push(id)
    }
    pump()
  }

  function reset() {
    generation += 1
    for (const controller of pending.values()) controller.abort()
    pending.clear()
    queue = []
    const previous = outlooks.value
    outlooks.value = Object.fromEntries(currentInstIds().map(instId => [instId, {
      data: previous[instId]?.data || null, loading: false, error: '',
    }]))
    refresh()
  }

  const stopWatching = watch(() => currentInstIds().join(','), reset)
  function onVisibilityChange() { reset() }

  onMounted(() => {
    active = true
    reset()
    timer = window.setInterval(() => refresh(), REFRESH_MS)
    document.addEventListener('visibilitychange', onVisibilityChange)
  })
  onBeforeUnmount(() => {
    active = false
    generation += 1
    stopWatching()
    window.clearInterval(timer)
    document.removeEventListener('visibilitychange', onVisibilityChange)
    for (const controller of pending.values()) controller.abort()
    pending.clear()
    queue = []
  })

  return { outlooks, refresh }
}
