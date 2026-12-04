import { computed, ref, watch } from 'vue'
import { fetchInstrumentAvailability } from '../utils/instrumentAvailability.js'
import { researchInstrumentCandidates, researchInstrumentOptions } from '../utils/researchInstruments.js'

export function useWatchlistPerpetuals(market, lookup = fetchInstrumentAvailability) {
  const availability = ref({})
  const checking = ref(false)
  const unavailable = ref(false)
  const retry = ref(0)
  const ids = computed(() => researchInstrumentCandidates(market.watchlist))
  const options = computed(() => researchInstrumentOptions(market.watchlist, availability.value))

  watch([() => ids.value.join(','), retry], async ([key], _, onCleanup) => {
    let current = true
    onCleanup(() => { current = false })
    const candidates = key ? key.split(',') : []
    unavailable.value = false
    if (!candidates.length) { availability.value = {}; checking.value = false; return }
    checking.value = true
    try {
      const result = await lookup(candidates)
      if (!current) return
      availability.value = result
      unavailable.value = candidates.some(id => !['missing', 'inactive', 'available'].includes(result[id]))
    } catch {
      if (current) { availability.value = {}; unavailable.value = true }
    } finally {
      if (current) checking.value = false
    }
  }, { immediate: true, flush: 'sync' })

  const status = computed(() => checking.value || market.watchlistSyncing ? '正在同步自选品种…'
    : unavailable.value ? '暂时无法确认自选合约，请重试。'
    : !options.value.length ? (market.readOnly ? '暂无可用的 USDT 永续合约。' : '自选中没有可用的 USDT 永续合约，请先添加自选。') : '')
  return { options, status, unavailable, retry: () => { retry.value++ } }
}
