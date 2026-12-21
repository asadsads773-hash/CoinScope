<script setup>
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import QuantLiquidations from './QuantLiquidations.vue'
import AdvancedMarketMetrics from './AdvancedMarketMetrics.vue'
import { useQuantMarketMetrics } from '../composables/useQuantMarketMetrics'
import { metricExpiry, metricIv, metricNumber, metricQuantity, metricSigned, metricTime, orderFlowCoverage, quantMetricInstId } from '../utils/quantMarketMetrics'

// The market cards and research request do not depend on the chart renderer.
const OrderFlowChart = defineAsyncComponent(() => import('./OrderFlowChart.vue'))
const chartHost = ref(null)
const chartVisible = ref(false)
watch(chartHost, (element, _, cleanup) => {
  if (!element || chartVisible.value) return
  if (!window.IntersectionObserver) { chartVisible.value = true; return }
  const observer = new IntersectionObserver(entries => {
    if (entries.some(entry => entry.isIntersecting)) {
      chartVisible.value = true
      observer.disconnect()
    }
  }, { rootMargin: '160px' })
  observer.observe(element)
  cleanup(() => observer.disconnect())
}, { flush: 'post' })
const props = defineProps({ instId: { type: String, required: true } })
const { metrics, refresh } = useQuantMarketMetrics(() => props.instId)
const coin = computed(() => props.instId.split('-')[0])
const supported = computed(() => Boolean(quantMetricInstId('basis', props.instId)))
const contractInstId = computed(() => quantMetricInstId('basis', props.instId))
const spot = computed(() => !props.instId.endsWith('-SWAP'))
const updating = computed(() => Object.values(metrics).some(metric => metric.loading))
const options = computed(() => metrics.options.data)
const flow = computed(() => metrics.orderFlow.data)
const flowScope = computed(() => String(flow.value?.scope || '').replaceAll('OKX', '该平台'))
const flowWarning = computed(() => String(flow.value?.warning || '').replaceAll('OKX', '公开'))
const flowCoverage = computed(() => orderFlowCoverage(flow.value))
const flowBuyPercent = computed(() => flow.value && flow.value.buyVolume + flow.value.sellVolume > 0 ? flow.value.buyVolume / (flow.value.buyVolume + flow.value.sellVolume) * 100 : 50)
const fundingInterval = computed(() => {
  const hours = (Date.parse(metrics.funding.data?.nextFundingTime) - Date.parse(metrics.funding.data?.fundingTime)) / 3600000
  return Number.isFinite(hours) && hours > 0 ? `每 ${metricQuantity(hours)} 小时结算` : ''
})
const imbalance = computed(() => metrics.orderBook.data?.imbalance)
const bidPercent = computed(() => typeof imbalance.value === 'number' ? (imbalance.value + 1) * 50 : 50)
const tone = value => typeof value !== 'number' ? '' : value > 0 ? 'positive' : value < 0 ? 'negative' : ''
</script>

<template>
  <section v-if="supported" class="panel quant-market-metrics" aria-label="公开市场指标" title="基础市场指标主要来自 OKX 免费公开 API；跨交易所与杠杆参考数据另附来源和覆盖口径。">
    <header class="qmm-heading"><div><span class="qmm-eyebrow">持仓 · 资金 · 成交</span><h2>{{ coin }} 市场指标</h2><p class="qmm-heading-scope">{{ coin }} 永续指标 · 主动成交与 CVD 使用{{ spot ? '现货统计' : '当前永续合约' }}</p></div><button type="button" class="text-action" :disabled="updating" @click="refresh()">{{ updating ? '更新中…' : '刷新指标' }}</button></header>

    <div class="qmm-grid">
      <article class="qmm-card" aria-label="未平仓合约量" :aria-busy="metrics.openInterest.loading">
        <div class="qmm-label"><h3>未平仓合约量</h3><span>Open Interest · OI</span></div>
        <strong class="qmm-value">{{ metricQuantity(metrics.openInterest.data?.contracts) }}<small>张</small></strong>
        <p class="qmm-secondary">{{ metricNumber(metrics.openInterest.data?.usdValue) }} <span>USD</span></p>
        <p class="qmm-scope">{{ contractInstId }} · 折合 {{ metricQuantity(metrics.openInterest.data?.coinVolume) }} {{ coin }}</p>
        <div v-if="metrics.openInterest.error" class="qmm-error" role="status"><span>{{ metrics.openInterest.error }}</span><button type="button" :disabled="metrics.openInterest.loading" @click="refresh('openInterest')">重试</button></div>
        <small v-else class="qmm-update">{{ metrics.openInterest.loading && !metrics.openInterest.data ? '正在读取…' : `数据时间 ${metricTime(metrics.openInterest.data?.updatedAt)}` }}</small>
      </article>

      <article class="qmm-card" aria-label="资金费率" :aria-busy="metrics.funding.loading">
        <div class="qmm-label"><h3>资金费率</h3><span>Funding Rate · 预估</span></div>
        <strong :class="['qmm-value', tone(metrics.funding.data?.fundingRate)]">{{ metricSigned(typeof metrics.funding.data?.fundingRate === 'number' ? metrics.funding.data.fundingRate * 100 : null, 4) }}<small>%</small></strong>
        <p class="qmm-secondary">{{ fundingInterval }} <span>正值多头付空头 · 负值空头付多头</span></p>
        <p class="qmm-scope">下次结算 {{ metricTime(metrics.funding.data?.fundingTime) }} · 最终费率以结算为准</p>
        <p v-if="metrics.funding.data?.stale || metrics.funding.data?.warning" class="qmm-warning">{{ metrics.funding.data.warning || '资金费率数据有延迟。' }}</p>
        <div v-if="metrics.funding.error" class="qmm-error" role="status"><span>{{ metrics.funding.error }}</span><button type="button" :disabled="metrics.funding.loading" @click="refresh('funding')">重试</button></div>
        <small v-else class="qmm-update">{{ metrics.funding.loading && !metrics.funding.data ? '正在读取…' : `数据时间 ${metricTime(metrics.funding.data?.datetime)}` }}</small>
      </article>

      <article class="qmm-card" aria-label="多空持仓人数比" :aria-busy="metrics.longShort.loading">
        <div class="qmm-label"><h3>多空持仓人数比</h3><span>Long / Short</span></div>
        <strong class="qmm-value">{{ metricNumber(metrics.longShort.data?.ratio, 3) }}<small>倍</small></strong>
        <p class="qmm-scope">{{ coin }} 合约账户 · 多头人数 / 空头人数 · 5 分钟</p>
        <div v-if="metrics.longShort.error" class="qmm-error" role="status"><span>{{ metrics.longShort.error }}</span><button type="button" :disabled="metrics.longShort.loading" @click="refresh('longShort')">重试</button></div>
        <small v-else class="qmm-update">{{ metrics.longShort.loading && !metrics.longShort.data ? '正在读取…' : `数据时间 ${metricTime(metrics.longShort.data?.updatedAt)}` }}</small>
      </article>

      <article class="qmm-card" aria-label="现货与永续基差" :aria-busy="metrics.basis.loading">
        <div class="qmm-label"><h3>现货与永续基差</h3><span>Basis</span></div>
        <strong :class="['qmm-value', tone(metrics.basis.data?.basis)]">{{ metricSigned(metrics.basis.data?.basis) }}<small>USDT</small></strong>
        <p class="qmm-secondary">{{ metricSigned(metrics.basis.data?.basisPercent, 4) }}% <span>永续价格 − 现货价格</span></p>
        <p class="qmm-scope">现货 {{ metricNumber(metrics.basis.data?.spotPrice) }} · 永续 {{ metricNumber(metrics.basis.data?.swapPrice) }} USDT</p>
        <div v-if="metrics.basis.error" class="qmm-error" role="status"><span>{{ metrics.basis.error }}</span><button type="button" :disabled="metrics.basis.loading" @click="refresh('basis')">重试</button></div>
        <small v-else class="qmm-update">{{ metrics.basis.loading && !metrics.basis.data ? '正在读取…' : `数据时间 ${metricTime(metrics.basis.data?.updatedAt)}` }}</small>
      </article>

      <article class="qmm-card" aria-label="订单簿不平衡" :aria-busy="metrics.orderBook.loading">
        <div class="qmm-label"><h3>订单簿不平衡</h3><span>OBI</span></div>
        <strong :class="['qmm-value', tone(imbalance)]">{{ metricSigned(imbalance, 4) }}</strong>
        <div v-if="metrics.orderBook.data" class="qmm-book-bar" aria-hidden="true"><i :style="{ width: `${bidPercent}%` }"></i></div>
        <div class="qmm-book-sides"><span>买 {{ metricQuantity(metrics.orderBook.data?.bidSize) }}</span><span>卖 {{ metricQuantity(metrics.orderBook.data?.askSize) }} 张</span></div>
        <p class="qmm-scope">买卖各前 20 档 · (买量 − 卖量) / (买量 + 卖量)</p>
        <div v-if="metrics.orderBook.error" class="qmm-error" role="status"><span>{{ metrics.orderBook.error }}</span><button type="button" :disabled="metrics.orderBook.loading" @click="refresh('orderBook')">重试</button></div>
        <small v-else class="qmm-update">{{ metrics.orderBook.loading && !metrics.orderBook.data ? '正在读取…' : `数据时间 ${metricTime(metrics.orderBook.data?.updatedAt)}` }}</small>
      </article>

      <article class="qmm-card" aria-label="成交量与成交额" :aria-busy="metrics.volume.loading">
        <div class="qmm-label"><h3>成交量与成交额</h3><span>24H Volume</span></div>
        <strong class="qmm-value qmm-volume-value">{{ metricNumber(metrics.volume.data?.turnoverComplete ? metrics.volume.data?.turnover24h : null) }}<small>USDT</small></strong>
        <p class="qmm-secondary">{{ metricQuantity(metrics.volume.data?.contracts24h) }} <span>张</span></p>
        <p class="qmm-scope">折合 {{ metricQuantity(metrics.volume.data?.coinVolume24h) }} {{ coin }} · 近 24 小时</p>
        <p class="qmm-scope">成交额：最近连续 96 根已收盘的 15 分钟 K 线汇总</p>
        <p v-if="metrics.volume.data?.turnoverWindowStart && metrics.volume.data?.turnoverWindowEnd" class="qmm-window">{{ metricTime(metrics.volume.data.turnoverWindowStart) }} — {{ metricTime(metrics.volume.data.turnoverWindowEnd) }}</p>
        <p v-if="metrics.volume.data && !metrics.volume.data.turnoverComplete" class="qmm-warning">成交额窗口尚未完整，等待行情补齐。</p>
        <p v-if="metrics.volume.data?.turnoverStale" class="qmm-warning">成交额数据有延迟。</p>
        <p v-if="metrics.volume.data?.warning" class="qmm-warning">{{ metrics.volume.data.warning }}</p>
        <div v-if="metrics.volume.error" class="qmm-error" role="status"><span>{{ metrics.volume.error }}</span><button type="button" :disabled="metrics.volume.loading" @click="refresh('volume')">重试</button></div>
        <small v-else class="qmm-update">{{ metrics.volume.loading && !metrics.volume.data ? '正在读取…' : `数据时间 ${metricTime(metrics.volume.data?.updatedAt)}` }}</small>
      </article>
    </div>

    <section class="qmm-flow" aria-label="主动买卖成交量与累计成交量差" :aria-busy="metrics.orderFlow.loading">
      <div class="qmm-options-heading"><div><h3>主动买卖成交量与累计成交量差</h3><p>{{ spot ? `${coin} 现货统计` : contractInstId }} · 5 分钟分桶</p></div><button type="button" class="text-action" :disabled="metrics.orderFlow.loading" @click="refresh('orderFlow')">{{ metrics.orderFlow.loading ? '更新中…' : '刷新成交' }}</button></div>
      <div class="qmm-flow-grid">
        <div class="qmm-taker"><span class="qmm-flow-label">主动买卖成交量 <small>Taker Buy / Sell</small></span><div class="qmm-taker-pair"><div><span>主动买入</span><strong class="positive">{{ metricQuantity(flow?.buyVolume) }}</strong></div><div><span>主动卖出</span><strong class="negative">{{ metricQuantity(flow?.sellVolume) }}</strong></div></div><div v-if="flow" class="qmm-book-bar" aria-hidden="true"><i :style="{ width: `${flowBuyPercent}%` }"></i></div><p class="qmm-scope">当前连续窗口合计 · 单位 {{ coin }}</p></div>
        <div class="qmm-cvd"><span class="qmm-flow-label">累计成交量差 <small>CVD</small></span><strong :class="['qmm-value', tone(flow?.cvd)]">{{ metricSigned(flow?.cvd, 6) }}<small>{{ coin }}</small></strong><p class="qmm-scope">主动买入 − 主动卖出 · 从当前窗口起点归零</p></div>
      </div>
      <div v-if="flow?.points?.length" ref="chartHost" style="min-height: 220px">
        <OrderFlowChart v-if="chartVisible" :points="flow.points" :unit="flow.unit" />
      </div>
      <p v-else-if="!metrics.orderFlow.error" class="qmm-flow-empty">{{ metrics.orderFlow.loading ? '正在读取主动成交…' : '等待主动成交数据。' }}</p>
      <p v-if="flow && !flowCoverage.complete" class="qmm-flow-partial" role="status">原统计窗口缺少 {{ flowCoverage.missing }} 个 5 分钟桶；当前展示最近连续 {{ flowCoverage.available }} / {{ flowCoverage.expected }} 个桶，CVD 从此连续窗口起点重新累计。</p>
      <p v-if="flow" class="qmm-flow-scope" :title="flow.scope">{{ flowScope }} · {{ flowCoverage.available }} 个连续桶{{ flowCoverage.complete ? ' · 窗口完整' : ' · 缩短后的可用窗口' }}<br />{{ metricTime(flow.windowStart) }} — {{ metricTime(flow.windowEnd) }} 北京时间</p>
      <div v-if="metrics.orderFlow.error" class="qmm-error" role="status"><span>{{ metrics.orderFlow.error }}</span><button type="button" :disabled="metrics.orderFlow.loading" @click="refresh('orderFlow')">重试</button></div>
      <p v-if="flowWarning" class="qmm-warning">{{ flowWarning }}</p>
      <p class="qmm-flow-note">滚动窗口变化时 CVD 起点会变化；不同窗口的累计值不能直接比较。</p>
    </section>

    <section class="qmm-options" aria-label="期权隐含波动率与未平仓量" :aria-busy="metrics.options.loading">
      <div class="qmm-options-heading"><div><h3>期权隐含波动率与未平仓量</h3><p>{{ coin }}-USD 期权</p></div><button type="button" class="text-action" :disabled="metrics.options.loading" @click="refresh('options')">{{ metrics.options.loading ? '更新中…' : '刷新期权' }}</button></div>
      <div class="qmm-options-grid">
        <div class="qmm-options-oi"><span>期权未平仓量 <small>Options OI</small></span><strong>{{ metricQuantity(options?.totalContracts) }} <small>张</small></strong><p>折合 {{ metricQuantity(options?.totalCoinVolume) }} {{ coin }}</p><p>{{ metricNumber(options?.totalUsdValue) }} USD</p><p>当前未到期 · {{ metricQuantity(options?.totalInstrumentCount) }} 个合约</p></div>
        <div class="qmm-options-iv"><span>近到期平值参考 <small>Mark IV</small></span><div class="qmm-iv-pair"><div><span>看涨 Call</span><strong>{{ metricIv(options?.call?.markIv) }}</strong><small>OI {{ metricQuantity(options?.call?.contracts) }} 张</small><small class="qmm-option-id">{{ options?.call?.instId || '—' }}</small></div><div><span>看跌 Put</span><strong>{{ metricIv(options?.put?.markIv) }}</strong><small>OI {{ metricQuantity(options?.put?.contracts) }} 张</small><small class="qmm-option-id">{{ options?.put?.instId || '—' }}</small></div></div><p>{{ metricExpiry(options?.referenceExpiry) }} 到期 · 行权价 {{ metricQuantity(options?.referenceStrike) }} USD</p><p>标的参考价 {{ metricNumber(options?.underlyingPrice) }} USD</p></div>
      </div>
      <div v-if="metrics.options.error" class="qmm-error" role="status"><span>{{ metrics.options.error }}</span><button type="button" :disabled="metrics.options.loading" @click="refresh('options')">重试</button></div>
      <p v-if="options?.warning" class="qmm-warning">{{ options.warning }}</p>
      <footer class="qmm-options-footer"><span>IV 为所选期权的标记隐含波动率</span><span>{{ metrics.options.loading && !options ? '正在读取…' : `数据时间 ${metricTime(options?.updatedAt)}` }}</span></footer>
    </section>
    <div class="qmm-liquidations"><QuantLiquidations :inst-id="contractInstId" /></div>
    <AdvancedMarketMetrics :inst-id="contractInstId" />
  </section>
  <section v-else class="panel quant-market-metrics" aria-label="公开市场指标支持范围">
    <header class="qmm-heading"><div><span class="qmm-eyebrow">持仓 · 资金 · 成交</span><h2>{{ coin }} 市场指标</h2><p class="qmm-heading-scope">{{ instId }} · 当前公开指标适配范围为 BTC、ETH</p></div></header>
    <div class="qmm-grid">
      <article class="qmm-card"><div class="qmm-label"><h3>持仓与资金指标</h3><span>OI · Funding · Long / Short</span></div><p class="qmm-warning">该品种尚未接入这些指标。</p></article>
      <article class="qmm-card"><div class="qmm-label"><h3>成交与盘口指标</h3><span>CVD · Basis · OBI · Volume</span></div><p class="qmm-warning">该品种的公开统计口径尚未适配。上方策略研究仍可使用实际 K 线。</p></article>
      <article class="qmm-card"><div class="qmm-label"><h3>期权与跨交易所指标</h3><span>Options · Leverage · Liquidations</span></div><p class="qmm-warning">当前数据来源未覆盖该品种。</p></article>
    </div>
  </section>
</template>

<style scoped src="./QuantMarketMetrics.css"></style>
