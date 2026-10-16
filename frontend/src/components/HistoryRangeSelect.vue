<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, useId } from 'vue'
import AppIcon from './AppIcon.vue'
import { historyRanges } from '../utils/chartHistory'

const props = defineProps({ modelValue: { type: String, default: '' } })
const emit = defineEmits(['update:modelValue'])
const root = ref(null)
const trigger = ref(null)
const options = ref([])
const open = ref(false)
const listId = useId()

async function showMenu(index = historyRanges.findIndex(item => item.value === props.modelValue)) {
  open.value = true
  await nextTick()
  options.value[Math.max(0, index)]?.focus()
}

function closeMenu(restoreFocus = false) {
  open.value = false
  if (restoreFocus) trigger.value?.focus()
}

function selectRange(value) {
  emit('update:modelValue', value)
  closeMenu(true)
}

function handleOptionKey(event, index) {
  const lastIndex = historyRanges.length - 1
  const target = { ArrowDown: (index + 1) % historyRanges.length,
    ArrowUp: (index + lastIndex) % historyRanges.length, Home: 0, End: lastIndex }[event.key]
  if (target == null) return
  event.preventDefault()
  options.value[target]?.focus()
}

function closeOutside(event) {
  if (!root.value?.contains(event.target)) closeMenu()
}

onMounted(() => document.addEventListener('pointerdown', closeOutside))
onBeforeUnmount(() => document.removeEventListener('pointerdown', closeOutside))
</script>

<template>
  <div ref="root" class="chart-history-select" @keydown.esc.prevent.stop="closeMenu(true)" @focusout="!root.contains($event.relatedTarget) && closeMenu()">
    <button ref="trigger" type="button" :class="['chart-lookback', { 'is-selected': modelValue, 'is-open': open }]"
      aria-label="选择历史观察范围" :aria-describedby="modelValue ? `${listId}-value` : undefined" aria-haspopup="listbox" :aria-expanded="open" :aria-controls="listId"
      @click="open ? closeMenu() : showMenu()" @keydown.down.prevent="showMenu()" @keydown.up.prevent="showMenu(historyRanges.length - 1)">
      <AppIcon name="clock" />
      <span>历史范围<span v-if="modelValue" :id="`${listId}-value`" class="chart-lookback-value">近{{ historyRanges.find(item => item.value === modelValue)?.label }}</span></span>
      <AppIcon name="chevronDown" class="chart-lookback-chevron" />
    </button>
    <ul v-if="open" :id="listId" class="chart-lookback-menu" role="listbox" aria-label="历史观察范围">
      <li v-for="(item, index) in historyRanges" :key="item.value" role="presentation">
        <button :ref="el => options[index] = el" type="button" role="option" tabindex="-1" :aria-selected="modelValue === item.value"
          :class="['chart-lookback-option', { active: modelValue === item.value }]" @click="selectRange(item.value)" @keydown="handleOptionKey($event, index)">
          <span class="chart-lookback-option-label">近{{ item.label }}</span>
          <span class="chart-lookback-option-interval">{{ item.intervalLabel }} K 线</span>
          <span class="chart-lookback-option-mark" aria-hidden="true">{{ modelValue === item.value ? '✓' : '' }}</span>
        </button>
      </li>
    </ul>
  </div>
</template>
