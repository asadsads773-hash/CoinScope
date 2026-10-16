import { onBeforeUnmount, onMounted, reactive, watch } from 'vue'
import api from '../utils/api'
import { quantMetricError, quantMetricFeeds, quantMetricInstId, quantMetricTimestamp, validQuantMetric } from '../utils/quantMarketMetrics'

export function useQuantMarketMetrics(resolveInstId) {
  const keys = Object.keys(quantMetricFeeds)
  const metrics = reactive(Object.fromEntries(keys.map(key => [key, { data: null, loading: false, error: '' }])))
  const requests = Object.fromEntries(keys.map(key => [key, { generation: 0, controller: null, timer: undefined }]))
  let active = false
  let disposed = false

  function stop(key) {
    const request = requests[key]
    window.clearTimeout(request.timer)
    request.timer = undefined
    request.generation += 1
    request.controller?.abort()
    request.controller = null
    metrics[key].loading = false
  }

  function schedule(key) {
    if (active && !disposed && quantMetricInstId(key, resolveInstId()) && document.visibilityState !== 'hidden') requests[key].timer = window.setTimeout(() => { void refreshOne(key) }, quantMetricFeeds[key].refreshMs)
  }

  async function refreshOne(key) {
    if (!requests[key]) return false
    stop(key)
    if (!active || disposed || document.visibilityState === 'hidden') return false
    const selectedInstId = resolveInstId()
    const instId = quantMetricInstId(key, selectedInstId)
    if (!instId) { metrics[key].data = null; metrics[key].error = ''; return false }
    const request = requests[key]
    const generation = request.generation
    const controller = new AbortController()
    request.controller = controller
    metrics[key].loading = true
    try {
      const response = await api.get(`/crypto/${encodeURIComponent(instId)}/${quantMetricFeeds[key].path}`, { signal: controller.signal, timeout: ['volume', 'orderFlow'].includes(key) ? 35000 : 20000 })
      if (disposed || controller.signal.aborted || generation !== request.generation || resolveInstId() !== selectedInstId) return false
      if (!validQuantMetric(key, response.data, instId)) throw new Error(`${quantMetricFeeds[key].label}响应不完整，请重试。`)
      const previous = metrics[key].data
      if (previous?.instId === instId && Date.parse(quantMetricTimestamp(key, response.data)) < Date.parse(quantMetricTimestamp(key, previous))) return false
      metrics[key].data = response.data
      metrics[key].error = ''
      return true
    } catch (failure) {
      if (!disposed && !controller.signal.aborted && generation === request.generation) {
        metrics[key].data = null
        metrics[key].error = quantMetricError(key, failure)
      }
      return false
    } finally {
      if (!disposed && generation === request.generation) { metrics[key].loading = false; request.controller = null; schedule(key) }
    }
  }

  function refresh(key) {
    return key ? refreshOne(key) : Promise.all(keys.map(refreshOne))
  }

  const stopWatching = watch(resolveInstId, () => {
    for (const key of keys) { metrics[key].data = null; metrics[key].error = '' }
    void refresh()
  }, { flush: 'sync' })

  function visibilityChanged() {
    if (document.visibilityState === 'hidden') keys.forEach(stop)
    else void refresh()
  }

  onMounted(() => { active = true; document.addEventListener('visibilitychange', visibilityChanged); void refresh() })
  onBeforeUnmount(() => { disposed = true; active = false; stopWatching(); keys.forEach(stop); document.removeEventListener('visibilitychange', visibilityChanged) })
  return { metrics, refresh }
}
