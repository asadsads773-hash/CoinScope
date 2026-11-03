<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import QuantMarketMetrics from '../components/QuantMarketMetrics.vue'
import StrategyResearchPanel from '../components/StrategyResearchPanel.vue'
import { useMarketStore } from '../stores/market'
import { isResearchInstrument, researchInstrumentOptions } from '../utils/researchInstruments'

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
  return isResearchInstrument(id) ? id : 'BTC-USDT-SWAP'
}
function validatedBar(value) {
  return bars.some(item => item.value === value) ? value : '15m'
}
const instId = ref(validatedInstrument(route.query.instId))
const bar = ref(validatedBar(route.query.bar))
const instruments = computed(() => researchInstrumentOptions(market.watchlist, [], instId.value))

watch(() => [route.query.instId, route.query.bar], ([instrument, interval]) => {
  instId.value = validatedInstrument(instrument)
  bar.value = validatedBar(interval)
  if (interval === '1m') void updateSelection()
}, { immediate: true })

function updateSelection() {
  return router.replace({ name: 'market-research', query: { ...route.query, instId: instId.value, bar: bar.value } })
}
</script>

<template>
  <div class="page-stack market-research-page">
    <header class="terminal-page-head market-research-heading"><div><div class="eyebrow"><span class="eyebrow-line"></span>MARKET RESEARCH</div><h1>市场研究</h1><p>独立查看市场状态、候选策略及持仓、资金和成交数据。</p></div><span class="market-research-readonly">研究信号 · 不自动下单</span></header>
    <section class="panel market-research-controls" aria-label="选择市场研究范围">
      <label for="market-research-instrument"><span>研究永续合约</span><select id="market-research-instrument" v-model="instId" @change="updateSelection"><option v-for="item in instruments" :key="item.instId" :value="item.instId">{{ item.label }}</option></select></label>
      <label for="market-research-bar"><span>研究 K 线周期</span><select id="market-research-bar" v-model="bar" @change="updateSelection"><option v-for="item in bars" :key="item.value" :value="item.value">{{ item.label }}</option></select></label>
      <p>自选品种可在这里研究；现货自选以对应永续作为候选，不会新增合约收藏。信号使用已收盘 K 线，各项指标显示自己的统计范围。</p>
    </section>
    <div class="market-research-workbench"><StrategyResearchPanel :inst-id="instId" :bar="bar" /><QuantMarketMetrics :inst-id="instId" /></div>
  </div>
</template>

<style scoped src="./MarketResearchView.css"></style>
