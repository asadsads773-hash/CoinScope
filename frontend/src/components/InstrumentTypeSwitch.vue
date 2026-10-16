<script setup>
import { computed } from 'vue'
import { instrumentVariants } from '../utils/instruments'

const props = defineProps({ instId: { type: String, required: true } })
const emit = defineEmits(['select'])
const variants = computed(() => instrumentVariants(props.instId))
const options = [{ key: 'spot', label: '现货' }, { key: 'swap', label: '永续合约' }]
const note = computed(() => {
  if (!variants.value.spot) return 'QQQ 仅提供永续合约'
  if (props.instId.startsWith('XAU')) return props.instId.endsWith('-SWAP') ? 'XAU/USDT · 黄金永续' : 'XAUT/USDT · 黄金代币'
  return ''
})
</script>

<template>
  <div class="instrument-type-control">
    <div class="instrument-type-switch" role="group" aria-label="选择现货或永续合约">
      <button v-for="option in options" :key="option.key" type="button"
        :class="{ active: instId === variants[option.key] }"
        :aria-pressed="instId === variants[option.key]" :disabled="!variants[option.key]"
        :title="variants[option.key] || '当前品种暂无现货行情'"
        @click="emit('select', variants[option.key])">{{ option.label }}</button>
    </div>
    <span v-if="note" class="instrument-type-note">{{ note }}</span>
  </div>
</template>
