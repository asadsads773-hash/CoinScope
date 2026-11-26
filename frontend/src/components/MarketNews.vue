<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'

const props = defineProps({
  limit: { type: Number, default: 12 },
  title: { type: String, default: '市场资讯' },
})

const items = ref([])
const ready = ref(false)
const updatedAt = ref('')
const upstreamConnected = ref(false)
const streamState = ref('connecting')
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
          <a class="news-source" :href="item.url" target="_blank" rel="noopener noreferrer">金十原文</a>
        </div>
      </li>
    </ol>
  </div>
</template>
