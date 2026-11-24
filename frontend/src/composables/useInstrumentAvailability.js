import { computed, shallowRef, watch } from 'vue'
import { fetchInstrumentAvailability } from '../utils/instrumentAvailability.js'
import { isValidInstrument } from '../utils/instruments.js'

export function useInstrumentAvailability(readIds) {
  const key = computed(() => [...new Set(readIds().filter(isValidInstrument))].sort().join(','))
  const retryCount = shallowRef(0)
  const availability = shallowRef({})
  watch([key, retryCount], async ([requested], previous, onCleanup) => {
    let canceled = false
    onCleanup(() => { canceled = true })
    if (!requested) { availability.value = {}; return }
    const ids = requested.split(',')
    const lastResult = requested === previous?.[0] ? availability.value : {}
    availability.value = Object.fromEntries(ids.map(id => [id, lastResult[id] === 'available' ? 'available' : 'loading']))
    const statuses = await fetchInstrumentAvailability(ids)
    if (!canceled) availability.value = statuses
  }, { immediate: true })
  return { availability, retry: () => { retryCount.value += 1 } }
}
