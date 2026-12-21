import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { validStrategyResearch } from '../utils/strategyResearch'
import { isResearchInstrument } from '../utils/researchInstruments'

// Opt in only from the read-only research panel. Never reuse a trading decision.
const recentResearch = new WeakMap()

export function useStrategyResearch(resolveSelection, { refreshOnClose = false, previewScope } = {}) {
  const data = ref(null)
  const loading = ref(false)
  const error = ref('')
  let active = false, disposed = false, timer, controller, generation = 0
  const selection = () => { const value = resolveSelection(); return { instId: value.instId, bar: value.bar } }
  const same = (a, b) => a.instId === b.instId && a.bar === b.bar

  function stop() {
    window.clearTimeout(timer)
    timer = undefined
    generation += 1
    controller?.abort()
    controller = undefined
    loading.value = false
  }

  function schedule() {
    if (!active || disposed || document.visibilityState === 'hidden') return
    const interval = { '15m': 900_000, '1H': 3_600_000, '4H': 14_400_000 }[selection().bar]
    const delay = refreshOnClose && data.value && interval ? interval - Date.now() % interval + 3000 : 30_000
    timer = window.setTimeout(() => { void refresh() }, delay)
  }

  async function refresh() {
    stop()
    if (!active || disposed || document.visibilityState === 'hidden') return false
    const requested = selection()
    if (!isResearchInstrument(requested.instId) || !['15m', '1H', '4H'].includes(requested.bar)) { data.value = null; error.value = ''; return false }
    const interval = { '15m': 900000, '1H': 3600000, '4H': 14400000 }[requested.bar]
    const closed = () => (Math.floor(Date.now() / interval) - 1) * interval
    const previous = previewScope && recentResearch.get(previewScope)
    if (!data.value && previous && same(previous.snapshot, requested)
        && performance.now() < previous.until && previous.closed === closed()) {
      data.value = previous.snapshot
    }
    const requestGeneration = generation
    const requestController = new AbortController()
    controller = requestController
    loading.value = true
    try {
      const response = await api.get('/quant/research', { params: requested, signal: requestController.signal, timeout: 30000 })
      if (disposed || requestController.signal.aborted || requestGeneration !== generation || !same(selection(), requested)) return false
      if (!validStrategyResearch(response.data, requested.instId, requested.bar)) throw new Error('策略研究响应不完整，请重试。')
      if (data.value && same(data.value, requested) && Date.parse(response.data.updatedAt) < Date.parse(data.value.updatedAt)) return false
      data.value = response.data
      if (previewScope) {
        const end = Date.parse(response.data.dataRange?.end ?? response.data.updatedAt)
        if (end === closed()) recentResearch.set(previewScope, {
          snapshot: response.data, closed: end, until: performance.now() + 15000,
        })
        else recentResearch.delete(previewScope)
      }
      error.value = ''
      return true
    } catch (failure) {
      if (!disposed && !requestController.signal.aborted && requestGeneration === generation) {
        if (previewScope) recentResearch.delete(previewScope)
        data.value = null
        const message = failure?.response?.data?.detail || failure?.message || ''
        error.value = /[\u4e00-\u9fff]/.test(message) ? message : '策略研究暂时无法读取，请重试。'
      }
      return false
    } finally {
      if (!disposed && requestGeneration === generation) { loading.value = false; controller = undefined; schedule() }
    }
  }

  const stopWatching = watch(() => { const value = selection(); return `${value.instId}|${value.bar}` }, () => { data.value = null; error.value = ''; void refresh() }, { flush: 'sync' })
  function visibilityChanged() { if (document.visibilityState === 'hidden') stop(); else void refresh() }
  onMounted(() => { active = true; document.addEventListener('visibilitychange', visibilityChanged); void refresh() })
  onBeforeUnmount(() => { disposed = true; active = false; stopWatching(); stop(); document.removeEventListener('visibilitychange', visibilityChanged) })
  return { data, loading, error, refresh }
}
