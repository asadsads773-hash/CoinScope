<script setup>
import { computed } from 'vue'
import { useAdvancedMarketMetrics } from '../composables/useAdvancedMarketMetrics'
import { advancedMetricSourceUrl } from '../utils/advancedMarketMetrics'
import { metricNumber, metricTime } from '../utils/quantMarketMetrics'
import { candleOutlookTime } from '../utils/candleOutlook'

const props = defineProps({ instId: { type: String, required: true } })
const { data, loading, error, refresh } = useAdvancedMarketMetrics(() => props.instId)
const elr = computed(() => data.value?.elr)
const liquidations = computed(() => data.value?.globalLiquidations)
const statuses = { READY: '可用', REFERENCE: '独立口径参考', STALE: '数据有延迟', UNAVAILABLE: '暂不可用' }
const liquidationReady = computed(() => ['READY', 'STALE'].includes(liquidations.value?.status))
const elrReady = computed(() => ['READY', 'REFERENCE', 'STALE'].includes(elr.value?.status))
const independentElr = computed(() => elr.value?.source === 'ASKTHETAPE_PUBLIC')
</script>

<template>
  <section class="advanced-market-metrics" aria-label="杠杆风险与跨交易所强平数据" :aria-busy="loading">
    <header><h3>杠杆风险与跨交易所强平</h3><button type="button" class="text-action" :disabled="loading" @click="refresh">{{ loading ? '读取中…' : '刷新风险数据' }}</button></header>
    <p v-if="error" class="advanced-error" role="status">{{ error }}<button type="button" :disabled="loading" @click="refresh">重试</button></p>
    <div class="advanced-metrics-grid">
      <article :aria-label="independentElr ? 'BTC 杠杆参考（ELR 独立口径）' : '预估杠杆率 ELR'"><div class="advanced-metric-heading"><h4>{{ independentElr ? 'BTC 杠杆参考' : '预估杠杆率' }} <small>{{ independentElr ? 'ELR 独立口径' : 'ELR' }}</small></h4><span>{{ elr ? statuses[elr.status] : loading ? '读取中' : '等待数据' }}</span></div><strong class="advanced-value">{{ metricNumber(elrReady ? elr.value : null, independentElr ? 5 : 4) }} <small>比值</small></strong><template v-if="independentElr && elrReady"><dl class="advanced-elr-inputs"><div><dt>提供方 BTC 合约持仓量</dt><dd>{{ metricNumber(elr.openInterestBtc, 0) }} BTC</dd></div><div><dt>提供方钱包储备量</dt><dd>{{ metricNumber(elr.reserveBtc, 0) }} BTC</dd></div></dl><p>以上持仓量 / 储备量 · {{ elr.dataDate }} 数据</p><p class="advanced-scope">{{ elr.venueCoverage }}<br />{{ elr.reserveCoverage }}</p><p class="advanced-warning">两侧覆盖范围不同，只作 BTC 市场背景参考；不能作为 {{ instId.split('-')[0] === 'ETH' ? 'ETH 杠杆率或' : '' }}标准 ELR，也不代表平均账户杠杆。</p><p class="advanced-scope">数据日截止 {{ candleOutlookTime(elr.asOf) }} 北京时间<br />源页面构建 {{ candleOutlookTime(elr.buildAt) }} 北京时间</p></template><p v-else>未平仓合约量 / 同口径交易所储备量</p><p v-if="elr?.reason" class="advanced-unavailable">{{ elr.reason }}</p><p v-if="elr?.warning" class="advanced-warning">{{ elr.warning }}</p><p v-if="elr?.scope" class="advanced-scope">{{ elr.scope }}</p><p v-if="elrReady" class="advanced-scope">采集时间 {{ metricTime(elr.observedAt) }} 北京时间</p><a v-if="advancedMetricSourceUrl(elr?.sourceUrl)" :href="advancedMetricSourceUrl(elr.sourceUrl)" target="_blank" rel="noopener noreferrer">{{ independentElr ? '查看 AskTheTape 独立口径' : '查看定义与数据口径' }}</a></article>
      <article aria-label="跨交易所强平汇总"><div class="advanced-metric-heading"><h4>跨交易所强平汇总 <small>24H</small></h4><span>{{ liquidations ? statuses[liquidations.status] : loading ? '读取中' : '等待数据' }}</span></div><strong class="advanced-value">{{ liquidationReady ? '约 ' : '' }}{{ metricNumber(liquidationReady ? liquidations.totalUsd : null, 0) }} <small>USD</small></strong><dl><div><dt>多仓强平</dt><dd>{{ liquidationReady ? '约 ' : '' }}{{ metricNumber(liquidationReady ? liquidations.longUsd : null, 0) }} USD</dd></div><div><dt>空仓强平</dt><dd>{{ liquidationReady ? '约 ' : '' }}{{ metricNumber(liquidationReady ? liquidations.shortUsd : null, 0) }} USD</dd></div></dl><p class="advanced-scope">{{ liquidations?.scope || '全部覆盖币种 · Coinalyze 所跟踪的交易所与合约' }} · 非所有交易所的完整总量</p><p v-if="liquidations?.reason" class="advanced-unavailable">{{ liquidations.reason }}</p><p v-if="liquidations?.warning" class="advanced-warning">{{ liquidations.warning }}</p><p v-if="liquidationReady" class="advanced-scope">采集时间 {{ metricTime(liquidations.observedAt) }} 北京时间；源页面未公布精确更新时间。</p><a v-if="advancedMetricSourceUrl(liquidations?.sourceUrl)" :href="advancedMetricSourceUrl(liquidations.sourceUrl)" target="_blank" rel="noopener noreferrer">查看 Coinalyze 公开汇总</a></article>
    </div>
  </section>
</template>

<style scoped>
.advanced-market-metrics { border-top: 1px solid var(--line); }
.advanced-market-metrics > header { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 15px 20px; }
.advanced-market-metrics > header h3 { margin: 0; color: var(--ink); font: 600 13px/1.6 var(--display); }
.advanced-market-metrics > header button { flex: 0 0 auto; font-size: 11px; }
.advanced-metrics-grid { display: grid; grid-template-columns: minmax(0, .85fr) minmax(0, 1.15fr); gap: 20px; padding: 0 20px 19px; }
.advanced-metrics-grid article { min-width: 0; }
.advanced-metrics-grid article:first-child { padding-right: 20px; border-right: 1px solid var(--line); }
.advanced-metric-heading { display: flex; align-items: baseline; flex-wrap: wrap; gap: 5px 10px; }
.advanced-metric-heading h4 { margin: 0; color: var(--muted); font-size: 11px; font-weight: 500; }
.advanced-metric-heading small { margin-left: 3px; color: var(--faint); font: 9px var(--mono); }
.advanced-metric-heading > span { color: var(--faint); font-size: 9px; }
.advanced-value { display: block; margin: 12px 0 10px; color: var(--ink); font: 500 clamp(16px, 1.4vw, 21px)/1.6 var(--mono); overflow-wrap: anywhere; }
.advanced-value > small { color: var(--faint); font-size: 10px; }
.advanced-metrics-grid p { margin: 7px 0; color: var(--muted); font-size: 10px; line-height: 1.8; overflow-wrap: anywhere; }
.advanced-metrics-grid p.advanced-scope { color: var(--faint); font-size: 9px; }
.advanced-metrics-grid p.advanced-warning { color: #966114; }
.advanced-metrics-grid dl { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin: 10px 0; }
.advanced-metrics-grid dt { color: var(--faint); font-size: 9px; }
.advanced-metrics-grid dd { margin: 5px 0 0; color: var(--muted); font: 10px/1.7 var(--mono); overflow-wrap: anywhere; }
.advanced-metrics-grid dl.advanced-elr-inputs { grid-template-columns: minmax(0, 1fr); }
.advanced-metrics-grid a { display: inline-block; margin-top: 5px; color: var(--green); font-size: 10px; line-height: 1.8; }
.advanced-error { display: flex; justify-content: space-between; gap: 12px; margin: 0 20px 15px; color: var(--red); font-size: 11px; line-height: 1.8; }
.advanced-error button { flex: 0 0 auto; border: 0; color: var(--green); background: transparent; font-size: 11px; cursor: pointer; }
.advanced-market-metrics button:focus-visible, .advanced-market-metrics a:focus-visible { outline: 2px solid var(--green); outline-offset: 4px; }
@media (max-width: 600px) { .advanced-market-metrics > header { padding: 14px 16px; } .advanced-metrics-grid { grid-template-columns: minmax(0, 1fr); gap: 16px; padding: 0 16px 16px; } .advanced-metrics-grid article:first-child { padding: 0 0 13px; border-right: 0; border-bottom: 1px solid var(--line); } .advanced-error { margin-inline: 16px; } }
</style>
