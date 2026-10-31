<script setup>
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import AppIcon from './AppIcon.vue'
import { money, signed, quantity, fundingPercent, timeLabel } from '../utils/format'
import { useMarketStore } from '../stores/market'
import { instrumentLabel, instrumentVolumeUnit, instrumentMarketType } from '../utils/instruments'

const props = defineProps({
  instIds: { type: Array, required: true },
  tickers: { type: Object, required: true },
  removable: { type: Boolean, default: false },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  emptyMessage: { type: String, default: '暂无交易对。' },
})
const emit = defineEmits(['remove'])
const market = useMarketStore()
const hasPerpetual = computed(() => props.instIds.some(id => id.endsWith('-SWAP')))
const sortKey = ref('')
const sortDirection = ref('descending')
const columns = computed(() => [
  { key: 'last', label: '最新价格' },
  { key: 'change24h', label: '24 小时涨跌' },
  { key: 'changePercent24h', label: '24 小时涨幅' },
  { key: 'volume24h', label: '24 小时成交量' },
  { key: 'turnover24h', label: '24 小时成交额' },
  ...(hasPerpetual.value ? [{ key: 'fundingRate', label: '资金费率（预估）' }] : []),
])
const hasQuotes = computed(() => props.instIds.some((instId) => props.tickers[instId]))
const errorMessage = computed(() => props.error.replace(/okx/gi, '行情源'))
const rows = computed(() => {
  const list = props.instIds.map((instId, index) => ({ instId, ticker: props.tickers[instId], index }))
  if (!sortKey.value) return list

  return list.sort((first, second) => {
    const firstValue = numeric(sortValue(first))
    const secondValue = numeric(sortValue(second))
    if (firstValue === null && secondValue === null) return first.index - second.index
    if (firstValue === null) return 1
    if (secondValue === null) return -1
    const difference = firstValue - secondValue
    return (sortDirection.value === 'ascending' ? difference : -difference) || first.index - second.index
  })
})

function numeric(value) {
  if (value === null || value === undefined || value === '' || (typeof value === 'string' && !value.trim())) return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

function tone(value) {
  const number = numeric(value)
  return number === null || number === 0 ? 'neutral' : number > 0 ? 'positive' : 'negative'
}

function percent(value) {
  return numeric(value) === null ? '—' : `${signed(value, 2)}%`
}

function amount(row) {
  return row.instId.endsWith('-SWAP') ? market.turnovers[row.instId]?.turnover24h : row.ticker?.turnover24h
}

function sortValue(row) {
  if (sortKey.value === 'turnover24h') return amount(row)
  if (sortKey.value === 'fundingRate') return market.fundingRates[row.instId]?.fundingRate
  return row.ticker?.[sortKey.value]
}

function amountTitle(row) {
  return row.instId.endsWith('-SWAP')
    ? market.metricErrors[row.instId + '|turnover'] || market.turnovers[row.instId]?.warning || '最近 1,440 根分钟 K 线真实成交额汇总，包含当前分钟。'
    : '过去 24 小时真实成交额'
}

function setSort(key) {
  if (sortKey.value === key) {
    sortDirection.value = sortDirection.value === 'descending' ? 'ascending' : 'descending'
  } else {
    sortKey.value = key
    sortDirection.value = 'descending'
  }
}
</script>

<template>
  <div class="quote-table-wrap">
    <div v-if="!rows.length" class="quote-table-empty"><div class="empty-state-copy" role="status">{{ emptyMessage }}</div></div>
    <table v-else class="quote-table">
      <caption class="sr-only">行情品种，可通过列标题排序。</caption>
      <thead>
        <tr>
          <th scope="col">交易对</th>
          <th v-for="column in columns" :key="column.key" scope="col" :aria-sort="sortKey === column.key ? sortDirection : 'none'">
            <button class="table-sort" type="button" :class="{ active: sortKey === column.key }" @click="setSort(column.key)">
              {{ column.label }}
              <AppIcon v-if="sortKey === column.key" :name="sortDirection === 'ascending' ? 'arrowUp' : 'arrowDown'" />
              <span v-else class="sort-indicator" aria-hidden="true">↕</span>
              <span class="sr-only">{{ sortKey === column.key && sortDirection === 'descending' ? '，点击升序排列' : '，点击降序排列' }}</span>
            </button>
          </th>
          <th v-if="removable" scope="col"><span class="sr-only">管理自选</span></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="row.instId" class="quote-row">
          <td>
            <RouterLink class="instrument-link" :to="`/markets/${row.instId}`" :aria-label="`查看 ${instrumentLabel(row.instId)} ${instrumentMarketType(row.instId)}行情`">
              <span class="instrument-badge" :data-asset="row.instId.split('-')[0]" aria-hidden="true">{{ row.instId.split('-')[0].slice(0, 1) }}</span>
              <span class="instrument-label"><span class="ticker">{{ instrumentLabel(row.instId) }}</span><span class="company">{{ row.ticker?.name || row.instId.split('-')[0] }} · {{ instrumentMarketType(row.instId) }}</span></span>
            </RouterLink>
          </td>
          <td class="mono price-cell">{{ money(row.ticker?.last, row.ticker?.quoteCcy) }}</td>
          <td :class="['mono', tone(row.ticker?.change24h)]">{{ signed(row.ticker?.change24h) }}</td>
          <td><span :class="['change-pill', tone(row.ticker?.changePercent24h)]">{{ percent(row.ticker?.changePercent24h) }}</span></td>
          <td class="quote-volume mono">{{ quantity(row.ticker?.volume24h) }}<span v-if="numeric(row.ticker?.volume24h) !== null" class="quote-unit"> {{ instrumentVolumeUnit(row.instId) }}</span></td>
          <td class="quote-volume mono" :title="amountTitle(row)">{{ quantity(amount(row), row.ticker?.quoteCcy || row.instId.split('-')[1]) }}<span v-if="row.instId.endsWith('-SWAP')" class="quote-subline">分钟汇总{{ market.turnovers[row.instId]?.stale || market.metricErrors[row.instId + '|turnover'] ? ' · 缓存' : '' }}</span></td>
          <td v-if="hasPerpetual" class="mono funding-cell" :title="market.metricErrors[row.instId + '|funding-rate'] || market.fundingRates[row.instId]?.warning || '结算前的预估费率；正值多头付空头，负值空头付多头。'">{{ row.instId.endsWith('-SWAP') ? fundingPercent(market.fundingRates[row.instId]?.fundingRate) : '—' }}<span v-if="row.instId.endsWith('-SWAP') && market.fundingRates[row.instId]" class="quote-subline">{{ market.fundingRates[row.instId].stale || market.metricErrors[row.instId + '|funding-rate'] ? '缓存 · ' : '' }}结算 {{ timeLabel(market.fundingRates[row.instId].fundingTime) }}</span></td>
          <td v-if="removable"><button class="icon-button remove-button" type="button" :aria-label="`移除 ${row.instId}`" @click="emit('remove', row.instId)"><AppIcon name="close" /></button></td>
        </tr>
      </tbody>
    </table>
    <div v-if="rows.length && errorMessage" class="quote-table-state notice error-notice" role="alert">{{ errorMessage }}{{ hasQuotes ? ' 已显示最近一次报价。' : ' 请刷新重试。' }}</div>
    <div v-else-if="rows.length && !hasQuotes" class="quote-table-state" role="status">{{ loading ? '正在读取行情…' : '尚未获取报价，请刷新重试。' }}</div>
  </div>
</template>

<style scoped>
.quote-table-empty { display: grid; place-items: center; min-width: 0; min-height: 120px; padding: 28px 16px; text-align: center; white-space: normal; overflow-wrap: anywhere; }
.quote-table-empty > .empty-state-copy { width: 100%; min-width: 0; color: var(--muted); font-size: 13px; line-height: 1.7; }
</style>
