<script setup>
import { computed } from 'vue'
import { useMarketStore } from '../stores/market'
import { fundingPercent, quantity, timeLabel } from '../utils/format'
import { instrumentVolumeUnit } from '../utils/instruments'

const props = defineProps({ instId: { type: String, required: true } })
const market = useMarketStore()
const ticker = computed(() => market.tickers[props.instId])
const perpetual = computed(() => props.instId.endsWith('-SWAP'))
const funding = computed(() => market.fundingRates[props.instId])
const turnover = computed(() => market.turnovers[props.instId])
const amount = computed(() => perpetual.value ? turnover.value?.turnover24h : ticker.value?.turnover24h)
const amountError = computed(() => market.metricErrors[`${props.instId}|turnover`] || turnover.value?.warning)
const fundingError = computed(() => market.metricErrors[`${props.instId}|funding-rate`] || funding.value?.warning)
const interval = computed(() => {
  const hours = (Date.parse(funding.value?.nextFundingTime) - Date.parse(funding.value?.fundingTime)) / 3_600_000
  return Number.isFinite(hours) && hours > 0 ? ` / ${quantity(hours, '小时', false)}` : ''
})
const amountTitle = computed(() => perpetual.value
  ? amountError.value || `最近 1,440 根分钟 K 线成交额汇总，包含当前未收盘分钟。${turnover.value?.windowStart ? `范围：${timeLabel(turnover.value.windowStart)} — ${timeLabel(turnover.value.windowEnd)}` : '正在补齐分钟数据。'}`
  : '报价接口提供的过去 24 小时真实成交额。')
</script>

<template>
  <div class="activity-stat"><dt>24h 成交量</dt><dd :title="quantity(ticker?.volume24h, instrumentVolumeUnit(instId), false)">{{ quantity(ticker?.volume24h, instrumentVolumeUnit(instId)) }}</dd></div>
  <div class="activity-stat" :title="amountTitle"><dt>{{ perpetual ? '近24h 成交额' : '24h 成交额' }}<span v-if="perpetual" class="metric-hint">分钟汇总</span></dt><dd>{{ quantity(amount, ticker?.quoteCcy || instId.split('-')[1]) }}<span v-if="perpetual && (amountError || turnover?.stale)" class="metric-warning">{{ amount == null ? '待补齐' : '缓存' }}</span></dd></div>
  <template v-if="perpetual">
    <div class="activity-stat funding-stat" title="下一次结算的预估费率，最终以结算为准；正值为多头付空头，负值为空头付多头。"><dt>资金费率<span class="metric-hint">预估</span></dt><dd>{{ fundingPercent(funding?.fundingRate) }}<span class="metric-hint">{{ interval }}</span><span v-if="fundingError || funding?.stale" class="metric-warning" :title="fundingError">缓存 / 待读取</span></dd></div>
    <div class="activity-stat"><dt>下次结算</dt><dd>{{ funding?.fundingTime ? timeLabel(funding.fundingTime) : '—' }}</dd></div>
  </template>
</template>
