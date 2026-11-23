<script setup>
import { ref, watch, onBeforeUnmount } from 'vue'
import api from '../utils/api'
const props = defineProps({ connected: Boolean })
const income = ref(null)
const error = ref('')
const loading = ref(false)
let timer, controller, generation = 0, disposed = false
const signed = value => value == null ? '—' : `${Number(value) > 0 ? '+' : ''}${Number(value).toLocaleString('en-US', { maximumFractionDigits: 8 })}`
async function load() {
  clearTimeout(timer)
  controller?.abort()
  const current = ++generation
  if (!props.connected || disposed) { income.value = null; loading.value = false; return }
  controller = new AbortController(); loading.value = true
  try {
    const response = await api.get('/quant/live/income', { signal: controller.signal, timeout: 45000 })
    if (current !== generation || disposed) return
    if (response.data?.scope !== 'ACCOUNT_LINEAR_SWAP_7D' || typeof response.data?.complete !== 'boolean') throw Error('收益响应不完整')
    income.value = response.data; error.value = ''
  } catch (e) {
    if (current !== generation || disposed) return
    income.value = null; error.value = '实际收益暂未更新，请重试。'
  } finally {
    if (current === generation && !disposed) { loading.value = false; if (props.connected) timer = setTimeout(load, 60000) }
  }
}
watch(() => props.connected, load, { immediate: true })
onBeforeUnmount(() => { disposed = true; ++generation; clearTimeout(timer); controller?.abort() })
</script>
<template>
  <section class="panel quant-income" aria-label="实际净收益">
    <div class="income-heading"><div><h2>已实现净收益 <small>近7天 · USDT永续账户</small></h2></div><button class="text-action" :disabled="loading || !connected" @click="load">{{ loading ? '读取中…' : '刷新收益' }}</button></div>
    <div class="income-values"><div><span>实际净收益 · USDT</span><strong :class="Number(income?.netRealizedPnl) < 0 ? 'negative' : 'positive'">{{ signed(income?.netRealizedPnl) }}</strong></div><div><span>成交及结算盈亏</span><strong>{{ signed(income?.grossRealizedPnl) }}</strong></div><div><span>手续费收支</span><strong>{{ signed(income?.tradingFees) }}</strong></div><div><span>资金费收支</span><strong>{{ signed(income?.fundingPnl) }}</strong></div></div>
    <p v-if="error" class="negative" role="alert">{{ error }}</p><p v-else>{{ connected ? income?.message || '正在读取实际结算账单。' : '连接模拟账户后显示实际收益。' }}</p>
    <p v-if="income?.asOf">账单截止 {{ new Date(income.asOf).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }} · 支出为负，返佣及收到的资金费为正</p>
  </section>
</template>
<style scoped>
.quant-income { padding: 22px; margin-bottom: 22px; }
.income-heading { display: flex; justify-content: space-between; gap: 18px; align-items: start; }
h2 { font-size: 18px; margin: 0 0 8px; } h2 small { font-size: 12px; font-weight: 400; color: var(--muted); }
p { font-size: 12px; color: var(--muted); margin: 8px 0 0; line-height: 1.7; }
.income-values { display: grid; grid-template-columns: repeat(4, minmax(0,1fr)); gap: 16px; margin: 22px 0; }
.income-values span { display: block; font-size: 12px; color: var(--muted); margin-bottom: 9px; }
.income-values strong { font-size: 21px; overflow-wrap: anywhere; }
@media(max-width:650px) { .income-values { grid-template-columns: repeat(2,minmax(0,1fr)); } .income-heading { flex-wrap: wrap; } }
</style>
