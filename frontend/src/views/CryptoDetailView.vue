<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppIcon from '../components/AppIcon.vue'
import MarketChart from '../components/MarketChart.vue'
import InstrumentTypeSwitch from '../components/InstrumentTypeSwitch.vue'
import MarketActivity from '../components/MarketActivity.vue'
import QuantMarketMetrics from '../components/QuantMarketMetrics.vue'
import CandleOutlookPanel from '../components/CandleOutlookPanel.vue'
import { useMarketStore } from '../stores/market'
import { useTickerPolling } from '../composables/useTickerPolling'
import { useInstrumentAvailability } from '../composables/useInstrumentAvailability.js'
import { money, signed } from '../utils/format'
import { instrumentLabel, instrumentMarketType, instrumentVariants, overviewInstruments } from '../utils/instruments'
import { candleOutlookBar, candleOutlookBars } from '../utils/candleOutlook'
import { confirmWatchlistRemoval, watchlistRemovalFeedback } from '../utils/watchlistRemoval'

const route = useRoute()
const router = useRouter()
const market = useMarketStore()
const instId = computed(() => String(route.params.instId || '').toUpperCase())
const { availability, retry: retryAvailability } = useInstrumentAvailability(() => Object.values(instrumentVariants(instId.value)))
const selectedAvailability = computed(() => availability.value[instId.value])
const outlookBar = computed(() => candleOutlookBar(route.query.outlookBar))
const outlookAt = computed(() => typeof route.query.outlookAt === 'string' ? route.query.outlookAt : '')
const candleOutlookPanel = ref(null)
const ticker = computed(() => market.tickers[instId.value] || null)
const marketType = computed(() => instrumentMarketType(instId.value))
const instrumentName = computed(() => ticker.value?.name || overviewInstruments.find(item => item.instId === instId.value)?.name || instId.value.split('-')[0])
const inWatchlist = computed(() => market.watchlist.includes(instId.value))
const actionError = ref('')
const actionFeedback = ref('')
const watchBusy = ref(false)
const refreshing = ref(false)
let disposed = false

const changePercent = computed(() => finiteNumber(ticker.value?.changePercent24h))
const changeTone = computed(() => changePercent.value === null || changePercent.value === 0 ? 'neutral' : changePercent.value > 0 ? 'positive' : 'negative')
const dayRange = computed(() => {
  const low = finiteNumber(ticker.value?.low24h)
  const high = finiteNumber(ticker.value?.high24h)
  const last = finiteNumber(ticker.value?.last)
  if (low === null || high === null || last === null || high < low) return null
  return { position: high === low ? 50 : Math.max(0, Math.min(100, (last - low) / (high - low) * 100)) }
})
useTickerPolling(() => selectedAvailability.value === 'available' ? [instId.value] : [])
watch(instId, () => {
  actionError.value = ''
  actionFeedback.value = ''
})
onBeforeUnmount(() => { disposed = true })

function finiteNumber(value) {
  if (value === null || value === undefined || value === '') return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

function selectOutlook(selection) {
  if (!candleOutlookBars.some(item => item.value === selection?.bar)) return
  const query = { ...route.query, outlookBar: selection.bar }
  if (selection.asOf) query.outlookAt = selection.asOf
  else delete query.outlookAt
  return router.replace({ name: 'crypto-detail', params: { instId: instId.value }, query })
}

function chartBarChanged(bar) {
  return selectOutlook({ bar, asOf: outlookAt.value })
}

async function chartCandleSelected(selection) {
  const selectedInstId = instId.value
  await selectOutlook(selection)
  await nextTick()
  if (disposed || instId.value !== selectedInstId) return
  candleOutlookPanel.value?.$el?.scrollIntoView({ behavior: 'auto', block: 'start' })
}

async function refreshNow() {
  if (refreshing.value || market.loading) return
  refreshing.value = true
  try {
    await market.fetchTickers([instId.value])
  } finally {
    if (!disposed) refreshing.value = false
  }
}

async function toggleWatchlist() {
  if (watchBusy.value) return
  const requestedInstId = instId.value
  const removing = inWatchlist.value
  if (removing && !confirmWatchlistRemoval(requestedInstId)) return
  watchBusy.value = true
  actionError.value = ''
  actionFeedback.value = ''
  try {
    if (removing) market.removeInstrument(requestedInstId)
    else await market.addInstrument(requestedInstId)
    if (!disposed && instId.value === requestedInstId) actionFeedback.value = removing ? watchlistRemovalFeedback(requestedInstId) : '已加入自选'
  } catch (requestError) {
    if (!disposed && instId.value === requestedInstId) actionError.value = requestError.message || '自选保存失败，请重试。'
  } finally {
    if (!disposed) watchBusy.value = false
  }
}
</script>

<template>
  <div class="page-stack crypto-detail">
    <div class="detail-back"><RouterLink to="/"><AppIcon name="arrowLeft" />返回总览</RouterLink><span>交易对详情</span></div>
    <div v-if="selectedAvailability !== 'available'" class="notice" role="status">
      <template v-if="selectedAvailability === 'missing' || selectedAvailability === 'inactive'">
        <span>{{ instId }} {{ selectedAvailability === 'missing' ? '未在行情源上架。' : '当前未开放。' }}</span>
        <InstrumentTypeSwitch :inst-id="instId" :availability="availability" @select="router.replace({ name: 'crypto-detail', params: { instId: $event }, query: route.query })" @retry="retryAvailability" />
      </template>
      <template v-else-if="selectedAvailability === 'unavailable'"><span>暂无法核验 {{ instId }}，请稍后重试。</span><button class="text-action" type="button" @click="retryAvailability">重试</button></template>
      <span v-else>正在核验 {{ instId }}…</span>
    </div>
    <template v-else>
    <section class="detail-hero">
      <div class="detail-name"><div><h1>{{ instrumentLabel(instId) }} <small>{{ instrumentName }}</small></h1><p>{{ ticker?.baseCcy || instId.split('-')[0] }} <span>/</span> {{ ticker?.quoteCcy || instId.split('-')[1] }} <span>·</span> {{ marketType }}</p></div></div>
      <button v-if="!market.readOnly" :class="['outline-action', { saved: inWatchlist }]" :disabled="watchBusy" :aria-busy="watchBusy" :aria-pressed="inWatchlist" @click="toggleWatchlist"><AppIcon name="star" />{{ watchBusy ? '保存中…' : inWatchlist ? '移出自选' : '加入自选' }}</button>
    </section>
    <div v-if="actionError" class="notice error-notice detail-action-notice" role="alert"><span>{{ actionError }}</span><button :disabled="watchBusy" @click="toggleWatchlist">重试</button></div>
    <div v-else-if="actionFeedback" class="detail-action-notice form-feedback" role="status">{{ actionFeedback }}</div>
    <div v-if="actionFeedback && market.watchlistSyncError" class="notice error-notice detail-action-notice" role="status"><span>{{ market.watchlistSyncError }}</span><button type="button" :disabled="market.watchlistSyncing" @click="market.syncSavedWatchlist()">{{ market.watchlistSyncing ? '同步中…' : '重试同步' }}</button></div>
    <div v-else-if="actionFeedback && market.watchlistSyncing" class="detail-action-notice form-feedback" role="status">正在同步自选…</div>
    <div v-if="market.error && !actionError" class="notice error-notice" role="alert"><span>{{ market.error }}</span><button :disabled="refreshing || market.loading" @click="refreshNow">{{ refreshing ? '刷新中…' : '重试' }}</button></div>
    <section class="detail-market-line">
      <div class="detail-price-block"><span class="featured-price-label">最新价格</span><strong>{{ money(ticker?.last, ticker?.quoteCcy) }}</strong><span v-if="changePercent !== null" :class="['change-pill', changeTone]">{{ signed(changePercent, 2) }}% <span>24h</span></span></div>
      <dl><div><dt>24h 最高</dt><dd>{{ money(ticker?.high24h, ticker?.quoteCcy) }}</dd></div><div><dt>24h 最低</dt><dd>{{ money(ticker?.low24h, ticker?.quoteCcy) }}</dd></div><div><dt>24h 开盘</dt><dd>{{ money(ticker?.open24h, ticker?.quoteCcy) }}</dd></div><MarketActivity :inst-id="instId" /></dl>
    </section>
    <section class="panel detail-chart-panel">
      <div class="panel-topline"><div><h2>价格走势</h2></div><span class="table-count">{{ instrumentLabel(instId) }}</span></div>
      <InstrumentTypeSwitch :inst-id="instId" :availability="availability" @select="router.replace({ name: 'crypto-detail', params: { instId: $event }, query: route.query })" @retry="retryAvailability" />
      <div :class="['day-range', 'detail-range', { 'is-unavailable': !dayRange }]"><div class="day-range-labels"><span>{{ money(ticker?.low24h, ticker?.quoteCcy) }}</span><span>24h 价格区间</span><span>{{ money(ticker?.high24h, ticker?.quoteCcy) }}</span></div><div class="day-range-track" aria-hidden="true"><span v-if="dayRange" class="day-range-marker" :style="{ left: dayRange.position + '%' }"></span></div></div>
      <MarketChart :inst-id="instId" :analysis-selectable="true" @candle-select="chartCandleSelected" @bar-change="chartBarChanged" />
    </section>
    <CandleOutlookPanel ref="candleOutlookPanel" :inst-id="instId" :bar="outlookBar" :as-of="outlookAt" @selection-change="selectOutlook" />
    <QuantMarketMetrics :inst-id="instId" />
    </template>
  </div>
</template>
