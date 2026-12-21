import { computed, ref, watch } from 'vue'
import { fetchInstrumentAvailability } from '../utils/instrumentAvailability.js'
import { researchInstrumentCandidates, researchInstrumentOptions } from '../utils/researchInstruments.js'

const recentCatalog = new WeakMap()

export function useWatchlistPerpetuals(market, lookup = fetchInstrumentAvailability, preview = false) {
  const availability = ref({})
  const checking = ref(false)
  const unavailable = ref(false)
  const retry = ref(0)
  const ids = computed(() => researchInstrumentCandidates(market.watchlist))
  const options = computed(() => researchInstrumentOptions(market.watchlist, availability.value))

  watch([() => ids.value.join(','), retry], async ([key], _, onCleanup) => {
    let current = true
    let retryTimer
    onCleanup(() => { current = false; clearTimeout(retryTimer) })
    const candidates = key ? key.split(',') : []
    unavailable.value = false
    if (!candidates.length) { availability.value = {}; checking.value = false; return }
    // Only the read-only market page may display a recent selection while rechecking.
    if (preview) {
      const last = recentCatalog.get(market)
      if (last?.key === key && performance.now() < last.until) availability.value = last.result
      else recentCatalog.delete(market)
    }
    checking.value = true
    try {
      const result = await lookup(candidates)
      if (!current) return
      availability.value = result
      const unresolved = id => !['missing', 'inactive', 'available'].includes(availability.value[id])
      const failed = candidates.filter(unresolved)
      if (preview) {
        if (failed.length) recentCatalog.delete(market)
        else recentCatalog.set(market, { key, result, until: performance.now() + 15000 })
      }
      unavailable.value = failed.length > 0
      if (failed.length) {
        // Retry only unknown contracts once. Keep confirmed options selectable throughout.
        retryTimer = setTimeout(async () => {
          try {
            const retryResult = await lookup(failed)
            if (!current) return
            availability.value = { ...result, ...retryResult }
            unavailable.value = candidates.some(unresolved)
          } catch { /* Manual retry remains available. */ }
        }, 2000)
      }
    } catch {
      if (current) {
        if (preview) recentCatalog.delete(market)
        availability.value = {}; unavailable.value = true
      }
    } finally {
      if (current) checking.value = false
    }
  }, { immediate: true, flush: 'sync' })

  const status = computed(() => checking.value || market.watchlistSyncing ? '正在同步自选品种…'
    : unavailable.value ? '暂时无法确认自选合约，请重试。'
    : !options.value.length ? (market.readOnly ? '暂无可用的 USDT 永续合约。' : '自选中没有可用的 USDT 永续合约，请先添加自选。') : '')
  return { options, status, unavailable, retry: () => { retry.value++ } }
}
