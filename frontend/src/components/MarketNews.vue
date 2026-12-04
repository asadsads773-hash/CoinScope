<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'

const props = defineProps({
  limit: { type: Number, default: 12 },
  title: { type: String, default: '市场资讯' },
  showObservation: Boolean,
})

const items = ref([])
const ready = ref(false)
const updatedAt = ref('')
const upstreamConnected = ref(false)
const streamState = ref('connecting')
const observation = ref(null)
const selectedMarket = ref('')
const observedMarkets = computed(() => {
  if (Array.isArray(observation.value?.markets) && observation.value.markets.length) return observation.value.markets
  if (!observation.value?.instrument) return []
  return [{ instrument: observation.value.instrument, volatility: { source: 'VXN', ...observation.value.vxn },
    opening: { [observation.value.bar || '15m']: observation.value.opening } }]
})
const currentMarket = computed(() => observedMarkets.value.find(market => market.instrument === selectedMarket.value)
  || observedMarkets.value[0])
const marketBarLabels = { '15m': '15 分钟', '1H': '1 小时', '4H': '4 小时' }
const assessments = computed(() => Object.fromEntries(
  (Array.isArray(observation.value?.assessments) ? observation.value.assessments : []).map(item => [item.id, item]),
))
const assessmentLabels = {
  PENDING: '待确认', INITIAL_BEARISH: '初判偏空', INITIAL_BULLISH: '初判偏多', NEUTRAL: '中性',
  CONFIRMED_BEARISH: '盘面支持利空', CONFIRMED_BULLISH: '盘面支持利好', DIVERGENT: '盘面分歧',
}
const status = computed(() => {
  if (streamState.value === 'failed') return '资讯连接中断'
  if (streamState.value === 'retrying' || streamState.value === 'open' && !upstreamConnected.value) {
    return ready.value ? '推送重连中 · 显示已收到的快讯' : '正在连接推送'
  }
  return upstreamConnected.value ? '实时推送' : '正在连接推送'
})
let stream

function shortTime(value) {
  const text = String(value || '')
  return text.length >= 16 ? text.slice(5, 16) : text
}

function updatedLabel(iso) {
  if (!iso) return ''
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleTimeString('zh-CN', {
    hour12: false, timeZone: 'Asia/Shanghai',
  })
}

function releaseLabel(iso) {
  if (!iso) return '待确认'
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? '待确认' : date.toLocaleString('zh-CN', {
    month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false, timeZone: 'Asia/Shanghai',
  })
}

function connect() {
  stream?.close()
  streamState.value = 'connecting'
  upstreamConnected.value = false
  const current = new EventSource(`/api/jin10/news/stream?limit=${Math.min(props.limit, 50)}`)
  stream = current
  current.addEventListener('feed', event => {
    if (stream !== current) return
    let feed
    try { feed = JSON.parse(event.data) } catch { return }
    if (!Array.isArray(feed?.items)) return
    streamState.value = 'open'
    upstreamConnected.value = feed.connected === true
    observation.value = feed.observation?.mode === 'SHADOW' ? feed.observation : null
    if (feed.ready === true) {
      items.value = feed.items
      updatedAt.value = updatedLabel(feed.updatedAt)
      ready.value = true
    }
  })
  current.onerror = () => {
    if (stream === current) {
      streamState.value = current.readyState === EventSource.CLOSED ? 'failed' : 'retrying'
      upstreamConnected.value = false
    }
  }
}

onMounted(connect)

onBeforeUnmount(() => {
  stream?.close()
  stream = null
})
</script>

<template>
  <div class="panel news-panel">
    <div class="panel-topline">
      <div><h2>{{ title }}</h2></div>
      <div class="news-meta">
        <span class="news-updated" role="status">{{ status }}</span>
        <span v-if="updatedAt" class="news-updated">更新于 {{ updatedAt }}</span>
        <button v-if="streamState === 'failed'" class="text-action" @click="connect">重新连接</button>
      </div>
    </div>

    <section v-if="showObservation" class="news-observation" aria-label="市场消息与情绪">
      <div class="news-observation-heading">
        <strong>市场消息与情绪</strong><span>只读观察</span>
        <select v-if="observedMarkets.length > 1" :value="currentMarket?.instrument" aria-label="观察合约"
                @change="selectedMarket = $event.target.value">
          <option v-for="market in observedMarkets" :key="market.instrument" :value="market.instrument">
            {{ market.instrument }}
          </option>
        </select>
      </div>
      <template v-if="observation">
        <dl>
          <div><dt>下一项宏观消息</dt><dd v-if="observation.calendar?.next">
            {{ observation.calendar.next.label }} · {{ releaseLabel(observation.calendar.next.releaseAt) }}
            <span v-if="observation.calendar.status === 'SEEDED'">· 已核验排期</span>
          </dd><dd v-else>等待核验排期</dd></div>
          <div v-if="currentMarket"><dt>{{ currentMarket.volatility?.source === 'REALIZED_VOL' ? '近 7 日实测波动' : currentMarket.volatility?.source }}</dt>
            <dd v-if="currentMarket.volatility?.status === 'READY'">
              {{ Number(currentMarket.volatility.close).toFixed(2) }}{{ currentMarket.volatility.source === 'REALIZED_VOL' ? '%' : '' }}
              · {{ currentMarket.volatility.high ? '高波动' : '常规波动' }} · {{ currentMarket.volatility.date }} 收盘
            </dd><dd v-else>{{ currentMarket.volatility?.status === 'STALE' ? '数据过期' : '等待收盘数据' }}</dd>
          </div>
          <div v-if="currentMarket"><dt>模拟开仓观察</dt>
            <dd v-for="(stats, bar) in currentMarket.opening" :key="bar">
              {{ marketBarLabels[bar] }} {{ stats?.observed || 0 }} 笔 · 规则命中 {{ stats?.wouldBlock || 0 }} 笔
            </dd>
          </div>
          <div v-if="currentMarket?.instrument === 'QQQ-USDT-SWAP'"><dt>核心 CPI 方向命中</dt><dd v-if="observation.scores?.['15m']?.samples || observation.scores?.['60m']?.samples">
            15 分钟 {{ observation.scores?.['15m']?.hits || 0 }}/{{ observation.scores?.['15m']?.samples || 0 }}
            · 60 分钟 {{ observation.scores?.['60m']?.hits || 0 }}/{{ observation.scores?.['60m']?.samples || 0 }}
          </dd><dd v-else>等待有效样本</dd></div>
        </dl>
        <p v-if="currentMarket?.instrument === 'QQQ-USDT-SWAP' && (observation.sources?.consensus === 'UNCONFIGURED' || observation.sources?.us2y === 'UNCONFIGURED')">
          <span v-if="observation.sources?.consensus === 'UNCONFIGURED'">市场预期数据源待接入。</span>
          <span v-if="observation.sources?.us2y === 'UNCONFIGURED'">盘中美国 2 年期收益率待接入。</span>
        </p>
        <p v-if="observation.archive?.GAP">已记录 {{ observation.archive.GAP }} 次资讯链路缺口。</p>
      </template>
      <p v-else>等待观察服务。</p>
    </section>

    <div v-if="!ready" class="news-state"><strong>{{ streamState === 'failed' ? '暂时无法读取快讯' : '等待金十快讯…' }}</strong></div>
    <div v-else-if="!items.length" class="news-state"><strong>暂无快讯</strong><span>金十快讯暂时没有新内容。</span></div>
    <ol v-else class="news-list">
      <li v-for="item in items" :key="item.id" class="news-item">
        <span class="news-time">{{ shortTime(item.time) }}</span>
        <div class="news-body">
          <p v-if="item.title" class="news-title">
            <span v-if="item.important" class="news-badge">重要</span>{{ item.title }}
          </p>
          <p v-if="item.content && item.content !== item.title" class="news-text">
            <span v-if="!item.title && item.important" class="news-badge">重要</span>{{ item.content }}
          </p>
          <p v-if="showObservation && currentMarket?.instrument === 'QQQ-USDT-SWAP' && assessments[item.id]" class="news-assessment">
            <strong>{{ assessmentLabels[(assessments[item.id].confirmation || assessments[item.id].initial).status] }}</strong>
            {{ (assessments[item.id].confirmation || assessments[item.id].initial).reason }}
          </p>
          <a class="news-source" :href="item.url" target="_blank" rel="noopener noreferrer">金十原文</a>
        </div>
      </li>
    </ol>
  </div>
</template>
