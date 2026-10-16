<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppIcon from './components/AppIcon.vue'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from './utils/instruments'
import { archiveError } from './utils/streamArchive'

const route = useRoute()
const router = useRouter()
const query = ref('')
const searchError = ref('')
const searchField = ref(null)
const navGroups = [
  { title: '工作台', items: [
    { label: '总览', to: '/', icon: 'dashboard' },
    { label: '自选', to: '/watchlist', icon: 'star' },
    { label: '市场研究', to: '/market-research', icon: 'chart' },
  ] },
  { title: '投资练习', items: [
    { label: '量化策略', to: '/quant-strategies', icon: 'command' },
    { label: '市场资讯', to: '/news', icon: 'compass', badge: '即将开放' },
  ] },
]
const pageTitle = computed(() => route.meta.label || '总览')

function submitSearch() {
  const symbol = normalizeInstId(query.value)
  if (!symbol) return
  if (isRemovedInstrument(symbol)) {
    searchError.value = '该交易对已移出行情范围。'
    return
  }
  if (!isValidInstrument(symbol)) {
    searchError.value = '请输入有效品种，例如 BTC、QQQ 或 XAUT。'
    return
  }
  searchError.value = ''
  query.value = ''
  router.push(`/markets/${symbol}`)
}

function clearSearch() {
  query.value = ''
  searchError.value = ''
  searchField.value?.focus()
}

function focusSearch(event) {
  if (event.key !== '/' || event.ctrlKey || event.metaKey || event.altKey || event.repeat) return
  if (event.target?.closest?.('input, textarea, select, [contenteditable="true"], [contenteditable=""]')) return
  event.preventDefault()
  searchField.value?.focus()
}

onMounted(() => document.addEventListener('keydown', focusSearch))
onBeforeUnmount(() => document.removeEventListener('keydown', focusSearch))
</script>

<template>
  <div class="app-shell">
    <a class="skip-link" href="#main-content">跳转到主要内容</a>
    <aside class="sidebar">
      <RouterLink class="brand" to="/" aria-label="CoinScope 首页">
        <span class="brand-mark"><span></span><span></span><span></span><span></span></span>
        <span class="brand-name">coin<span>scope</span><small>多资产行情工作台</small></span>
      </RouterLink>
      <div class="sidebar-divider"></div>
      <nav aria-label="主导航">
        <section v-for="group in navGroups" :key="group.title" class="nav-group">
          <div class="nav-heading">{{ group.title }}</div>
          <RouterLink v-for="item in group.items" :key="item.to" :to="item.to" class="nav-link" :class="{ 'nav-link-pending': item.badge }">
            <AppIcon :name="item.icon" />
            <span>{{ item.label }}</span>
            <small v-if="item.badge">{{ item.badge }}</small>
          </RouterLink>
        </section>
      </nav>
      <div class="sidebar-bottom">
        <div class="sidebar-note"><AppIcon name="chart" /><span>BTC · 纳指 ETF · 黄金</span></div>
        <RouterLink to="/profile" class="profile-link">
          <span class="profile-avatar">CS</span>
          <span class="profile-copy"><strong>访客模式</strong><small>本地工作区</small></span>
          <AppIcon name="chevronDown" />
        </RouterLink>
      </div>
    </aside>

    <div class="main-column">
      <header class="topbar">
        <div class="breadcrumb"><span>工作台</span><i>/</i><strong>{{ pageTitle }}</strong></div>
        <form class="global-search" role="search" @submit.prevent="submitSearch">
          <AppIcon name="search" />
          <input ref="searchField" v-model="query" type="search" placeholder="搜索币种或交易对，如 BTC" aria-label="搜索币种或交易对" maxlength="33" autocomplete="off" spellcheck="false" :aria-invalid="Boolean(searchError)" :aria-describedby="searchError ? 'global-search-error' : undefined" @input="searchError = ''" />
          <button v-if="query" class="search-clear" type="button" aria-label="清除搜索" @click="clearSearch"><AppIcon name="close" /></button>
          <kbd v-else aria-hidden="true" title="按 / 搜索">/</kbd>
          <span v-if="searchError" id="global-search-error" class="search-error" role="alert">{{ searchError }}</span>
        </form>
        <span class="today-label">多资产行情</span>
      </header>
      <main id="main-content" class="page-content" tabindex="-1"><div v-if="archiveError" class="notice error-notice archive-notice" role="alert">{{ archiveError }}</div><RouterView /></main>
      <footer class="app-footer"><span>COINSCOPE · 多资产行情工作台</span><span>行情数据仅供学习参考</span></footer>
    </div>
  </div>
</template>
