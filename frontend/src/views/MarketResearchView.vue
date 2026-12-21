<script setup>
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import QuantMarketMetrics from '../components/QuantMarketMetrics.vue'
import StrategyResearchPanel from '../components/StrategyResearchPanel.vue'
import { useMarketStore } from '../stores/market'
import { isResearchInstrument } from '../utils/researchInstruments'
import { useWatchlistPerpetuals } from '../composables/useWatchlistPerpetuals'

const route = useRoute()
const router = useRouter()
const market = useMarketStore()
const FusionExperiment = defineAsyncComponent(() => import('../components/LegacyFusionExperiment.vue'))
const fusion = computed(() => route.query.tab === 'fusion')
const scenario = ref('normal')
function section(tab) {
  return { name: 'quant-research', query: { ...route.query, tab: tab || 'market' } }
}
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
const { options: instruments, status: instrumentStatus, unavailable: instrumentsUnavailable, retry: retryInstruments } = useWatchlistPerpetuals(market, undefined, true)
const requestedInstId = computed(() => validatedInstrument(route.query.marketInstId ?? route.query.instId))
const instId = computed({
  get: () => requestedInstId.value
    ? instruments.value.find(item => item.instId === requestedInstId.value)?.instId || ''
    : instruments.value[0]?.instId || '',
  set: id => { void updateSelection(id) },
})
const requestedBar = computed(() => route.query.marketBar ?? route.query.bar)
const bar = ref(validatedBar(requestedBar.value))

watch(requestedBar, interval => {
  bar.value = validatedBar(interval)
  if (interval === '1m') void updateSelection(requestedInstId.value)
}, { immediate: true })

function updateSelection(instrument = instId.value) {
  // Keep candidate presets independent of changes to the market filters.
  const query = { ...route.query, marketInstId: instrument || undefined, marketBar: bar.value }
  if (query.bar === '1m' && !query.templateId) query.bar = bar.value
  return router.replace({ name: 'quant-research', query })
}
</script>

<template>
  <div class="page-stack market-research-page">
    <nav class="research-sections" aria-label="市场研究分区">
      <RouterLink :to="section(undefined)" custom v-slot="{ href, navigate }">
        <a :href="href" :aria-current="!fusion ? 'page' : undefined" @click="navigate">市场分析</a>
      </RouterLink>
      <RouterLink :to="section('fusion')" custom v-slot="{ href, navigate }">
        <a :href="href" :aria-current="fusion ? 'page' : undefined" @click="navigate">三期融合实验</a>
      </RouterLink>
      <span class="market-research-readonly">研究信号 · 不自动下单</span>
    </nav>
    <FusionExperiment v-if="fusion" v-model:scenario="scenario" />
    <template v-else>
    <section class="panel market-research-controls" aria-label="选择市场研究范围">
      <label for="market-research-instrument"><span>研究永续合约</span><select id="market-research-instrument" v-model="instId" :disabled="!instruments.length"><option v-if="!instId" disabled value="">请选择自选合约</option><option v-for="item in instruments" :key="item.instId" :value="item.instId">{{ item.label }}</option></select></label>
      <label for="market-research-bar"><span>研究 K 线周期</span><select id="market-research-bar" v-model="bar" @change="updateSelection(requestedInstId || instId)"><option v-for="item in bars" :key="item.value" :value="item.value">{{ item.label }}</option></select></label>
      <p v-if="instrumentStatus" role="status">{{ instrumentStatus }} <button v-if="instrumentsUnavailable" type="button" class="outline-action" @click="retryInstruments">重试</button><RouterLink v-else-if="!market.readOnly && !market.watchlistSyncing && !instruments.length" :to="{ name: 'watchlist' }">管理自选</RouterLink></p>
      <p v-else-if="!instId" role="status">这个合约不在可研究的自选中，请选择一个自选合约。</p>
      <p v-else>只显示自选中有可用永续合约的品种；信号使用已收盘 K 线。</p>
    </section>
    <div v-if="instId" class="market-research-workbench"><StrategyResearchPanel :inst-id="instId" :bar="bar" /><QuantMarketMetrics :inst-id="instId" /></div>
    </template>
  </div>
</template>

<style scoped src="./MarketResearchView.css"></style>
