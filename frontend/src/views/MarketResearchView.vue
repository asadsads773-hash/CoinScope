<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import QuantMarketMetrics from '../components/QuantMarketMetrics.vue'
import StrategyResearchPanel from '../components/StrategyResearchPanel.vue'
import { useMarketStore } from '../stores/market'
import { isResearchInstrument } from '../utils/researchInstruments'
import { useWatchlistPerpetuals } from '../composables/useWatchlistPerpetuals'

const route = useRoute()
const router = useRouter()
const market = useMarketStore()
const bars = [
  { value: '15m', label: '15 分钟' },
  { value: '1H', label: '1 小时' },
  { value: '4H', label: '4 小时' },
]
function validatedInstrument(value) {
  const id = typeof value === 'string' ? value.trim().toUpperCase() : ''
  return isResearchInstrument(id) ? id : ''
}
function validatedBar(value) {
  return bars.some(item => item.value === value) ? value : '15m'
}
const { options: instruments, status: instrumentStatus, unavailable: instrumentsUnavailable, retry: retryInstruments } = useWatchlistPerpetuals(market)
const requestedInstId = computed(() => validatedInstrument(route.query.instId))
const instId = computed({
  get: () => requestedInstId.value
    ? instruments.value.find(item => item.instId === requestedInstId.value)?.instId || ''
    : instruments.value[0]?.instId || '',
  set: id => { void updateSelection(id) },
})
const bar = ref(validatedBar(route.query.bar))

watch(() => route.query.bar, interval => {
  bar.value = validatedBar(interval)
  if (interval === '1m') void updateSelection(requestedInstId.value)
}, { immediate: true })

function updateSelection(instrument = instId.value) {
  return router.replace({ name: 'market-research', query: { ...route.query, instId: instrument || undefined, bar: bar.value } })
}
</script>

<template>
  <div class="page-stack market-research-page">
    <header class="terminal-page-head market-research-heading"><div><h1>市场研究</h1></div><span class="market-research-readonly">研究信号 · 不自动下单</span></header>
    <section class="panel market-research-controls" aria-label="选择市场研究范围">
      <label for="market-research-instrument"><span>研究永续合约</span><select id="market-research-instrument" v-model="instId" :disabled="!instruments.length"><option v-if="!instId" disabled value="">请选择自选合约</option><option v-for="item in instruments" :key="item.instId" :value="item.instId">{{ item.label }}</option></select></label>
      <label for="market-research-bar"><span>研究 K 线周期</span><select id="market-research-bar" v-model="bar" @change="updateSelection(requestedInstId || instId)"><option v-for="item in bars" :key="item.value" :value="item.value">{{ item.label }}</option></select></label>
      <p v-if="instrumentStatus" role="status">{{ instrumentStatus }} <button v-if="instrumentsUnavailable" type="button" class="outline-action" @click="retryInstruments">重试</button><RouterLink v-else-if="!market.readOnly && !market.watchlistSyncing && !instruments.length" :to="{ name: 'watchlist' }">管理自选</RouterLink></p>
      <p v-else-if="!instId" role="status">这个合约不在可研究的自选中，请选择一个自选合约。</p>
      <p v-else>只显示自选中有可用永续合约的品种；信号使用已收盘 K 线。</p>
    </section>
    <div v-if="instId" class="market-research-workbench"><StrategyResearchPanel :inst-id="instId" :bar="bar" /><QuantMarketMetrics :inst-id="instId" /></div>
  </div>
</template>

<style scoped src="./MarketResearchView.css"></style>
