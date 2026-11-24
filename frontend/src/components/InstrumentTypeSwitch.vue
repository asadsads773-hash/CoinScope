<script setup>
import { computed } from 'vue'
import { instrumentLabel, instrumentName, instrumentVariants } from '../utils/instruments.js'
import { instrumentTypeOptions } from '../utils/instrumentAvailability.js'
import { useInstrumentAvailability } from '../composables/useInstrumentAvailability.js'

const props = defineProps({ instId: { type: String, required: true }, availability: { type: Object, default: null } })
const emit = defineEmits(['select', 'retry'])
const variants = computed(() => instrumentVariants(props.instId))
const local = useInstrumentAvailability(() => props.availability ? [] : Object.values(variants.value))
const statuses = computed(() => props.availability ?? local.availability.value)
const options = computed(() => instrumentTypeOptions(props.instId, statuses.value))
const counterpart = computed(() => props.instId.endsWith('-SWAP') ? variants.value.spot : variants.value.swap)
const counterpartLabel = computed(() => props.instId.endsWith('-SWAP') ? '现货' : '永续合约')
const counterpartStatus = computed(() => statuses.value[counterpart.value])
const note = computed(() => {
  if (counterpartStatus.value === 'unavailable') return `${counterpartLabel.value}暂无法核验`
  if (counterpartStatus.value === 'missing') return `暂无对应${counterpartLabel.value}`
  if (counterpartStatus.value === 'inactive') return `对应${counterpartLabel.value}暂未开放`
  if (options.value.length === 2 && variants.value.spot.split('-')[0] !== variants.value.swap.split('-')[0]) {
    return `${instrumentLabel(props.instId)} · ${instrumentName(props.instId)}`
  }
  return ''
})

function retry() {
  if (props.availability) emit('retry')
  else local.retry()
}
</script>

<template>
  <div v-if="options.length || note" class="instrument-type-control">
    <div v-if="options.length" class="instrument-type-switch" role="group" aria-label="选择现货或永续合约">
      <button v-for="option in options" :key="option.key" type="button"
        :class="{ active: instId === option.instId }"
        :aria-pressed="instId === option.instId"
        :title="option.instId"
        @click="option.instId !== instId && emit('select', option.instId)">{{ option.label }}</button>
    </div>
    <span v-if="note" class="instrument-type-note">{{ note }} <button v-if="counterpartStatus === 'unavailable'" class="text-action" type="button" @click="retry">重试</button></span>
  </div>
</template>
