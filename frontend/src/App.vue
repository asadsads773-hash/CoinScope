<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppIcon from './components/AppIcon.vue'
import { isBareInstrument, isRemovedInstrument, isValidInstrument, normalizeInstId } from './utils/instruments'
import { authSession, logout } from './utils/authSession.js'
import './views/LoginView.css'

const route = useRoute()
const router = useRouter()
const query = ref('')
const searchError = ref('')
const searchField = ref(null)
const mobileSearchOpen = ref(false)
const signingOut = ref(false)
const signoutError = ref('')
const currentUser = computed(() => authSession.value.user)
const accountInitials = computed(() => (currentUser.value?.username || 'CS').slice(0, 2).toUpperCase())
const navigation = [
  { label:'交易工作台', to:'/', icon:'chart', pages:['dashboard','comparison','overview','watchlist','news','crypto-detail'] },
  { label:'量化研究', to:'/quant-research', icon:'dashboard', pages:['quant-research'] },
  { label:'自动交易', to:'/quant-strategies', icon:'command', pages:['quant-strategies','quant-real'] },
  { label:'收益分析', to:'/income', icon:'wallet', pages:['income'], account:true },
  { label:'系统管理', to:'/system', icon:'settings', pages:['system','okx-connections','ai-connections'], operator:true },
]
const visibleNav = computed(() => navigation.filter(item =>
  (!item.operator || currentUser.value?.canTrade === true)
  && (!item.account || currentUser.value?.canTrade === true || currentUser.value?.canTradeDemo === true)))
const section = computed(() => visibleNav.value.find(item => item.pages.includes(route.name)))
const pageTitle = computed(() => route.meta.label || '总览')

function preloadResearch(path) {
  if (path === '/quant-research' && route.path !== path && !navigator.connection?.saveData) {
    void import('./views/QuantResearchView.vue').catch(() => {})
  }
}

async function signOut() {
  if (signingOut.value) return
  signingOut.value = true
  signoutError.value = ''
  try { await logout() } catch { signoutError.value = '退出未完成，请重试。'; signingOut.value = false }
}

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
  const instId = isBareInstrument(query.value) ? query.value.trim() : symbol
  searchError.value = ''
  query.value = ''
  mobileSearchOpen.value = false
  router.push({ name: 'crypto-detail', params: { instId } })
}

function dismissSearch(event) {
  if (event.type === 'click' && event.composedPath().some(node => node.matches?.('.global-search, .mobile-search-toggle'))) return
  searchError.value = ''
  mobileSearchOpen.value = false
}

function toggleMobileSearch() {
  searchError.value = ''
  mobileSearchOpen.value = !mobileSearchOpen.value
  if (mobileSearchOpen.value) nextTick(() => searchField.value?.focus())
}

function clearSearch() {
  query.value = ''
  searchError.value = ''
  searchField.value?.focus()
}

function focusSearch(event) {
  if (event.defaultPrevented || event.isComposing) return
  if (event.key === 'Escape') return dismissSearch(event)
  if (event.key !== '/' || event.ctrlKey || event.metaKey || event.altKey || event.repeat) return
  if (event.target?.closest?.('input, textarea, select, [contenteditable="true"], [contenteditable=""]')) return
  event.preventDefault()
  mobileSearchOpen.value = true
  nextTick(() => searchField.value?.focus())
}

onMounted(() => {
  document.addEventListener('keydown', focusSearch)
  document.addEventListener('click', dismissSearch)
})
onBeforeUnmount(() => {
  document.removeEventListener('keydown', focusSearch)
  document.removeEventListener('click', dismissSearch)
})
</script>

<template>
  <RouterView v-if="route.name === 'login'" />
  <div v-else-if="!currentUser" class="session-loading" role="status">正在确认登录状态…</div>
  <div v-else class="app-shell">
    <a class="skip-link" href="#main-content">跳转到主要内容</a>
    <aside class="sidebar">
      <div class="sidebar-brand-row">
        <div class="brand"><img src="/favicon.svg" width="32" height="32" alt="" /><span class="brand-name">CoinScope</span></div>
        <div class="mobile-shell-actions">
          <button class="mobile-account-exit" type="button" :title="`退出账号 ${currentUser.username}`" :disabled="signingOut" @click="signOut">{{ signingOut ? '退出中…' : '退出' }}</button>
          <button class="mobile-search-toggle" type="button" :aria-label="mobileSearchOpen ? '收起搜索' : '展开搜索'" :aria-expanded="mobileSearchOpen" aria-controls="app-search-bar" @click="toggleMobileSearch"><AppIcon :name="mobileSearchOpen ? 'close' : 'search'" /></button>
        </div>
      </div>
      <p v-if="signoutError" class="mobile-account-error" role="alert">{{ signoutError }}</p>
      <div class="sidebar-divider"></div>
      <nav aria-label="主导航">
        <RouterLink v-for="item in visibleNav" :key="item.to" :to="item.to" class="nav-link"
          :class="{ 'router-link-active': section === item }" :aria-current="section === item ? 'page' : undefined"
          @pointerenter="preloadResearch(item.to)" @focus="preloadResearch(item.to)">
          <AppIcon :name="item.icon" /><span>{{ item.label }}</span>
        </RouterLink>
      </nav>
      <div class="sidebar-bottom">
        <RouterLink to="/profile" class="profile-link">
          <span class="profile-avatar" aria-hidden="true">{{ accountInitials }}</span>
          <span class="profile-copy"><strong>{{ currentUser.username }}</strong><small>{{ currentUser.canTradeDemo && currentUser.readOnly ? '模拟盘访客' : currentUser.readOnly ? '只读访客' : '已登录' }}</small></span>
          <AppIcon name="chevronDown" />
        </RouterLink>
        <button class="profile-signout" type="button" :disabled="signingOut" @click="signOut">{{ signingOut ? '正在退出…' : '退出登录' }}</button>
        <p v-if="signoutError" class="profile-signout-error" role="alert">{{ signoutError }}</p>
      </div>
    </aside>

    <div class="main-column">
      <header id="app-search-bar" :class="['topbar', { 'is-mobile-search-open': mobileSearchOpen }]">
        <div class="breadcrumb"><span>{{ section && section.label !== pageTitle ? section.label : 'CoinScope V12' }}</span><i>/</i><strong>{{ pageTitle }}</strong></div>
        <form class="global-search" role="search" @submit.prevent="submitSearch">
          <AppIcon name="search" />
          <input ref="searchField" v-model="query" type="search" placeholder="搜索币种或交易对，如 BTC" aria-label="搜索币种或交易对" maxlength="33" autocomplete="off" spellcheck="false" :aria-invalid="Boolean(searchError)" :aria-describedby="searchError ? 'global-search-error' : undefined" @input="searchError = ''" />
          <button v-if="query" class="search-clear" type="button" aria-label="清除搜索" @click="clearSearch"><AppIcon name="close" /></button>
          <kbd v-else aria-hidden="true" title="按 / 搜索">/</kbd>
          <span v-if="searchError" id="global-search-error" class="search-error" role="alert">{{ searchError }}</span>
        </form>
      </header>
      <main id="main-content" class="page-content" tabindex="-1">
        <nav v-if="section?.to === '/'" class="module-tools" aria-label="行情工具">
          <RouterLink to="/">行情与机会</RouterLink><RouterLink to="/comparison">四市场对比</RouterLink>
          <RouterLink to="/overview">总览</RouterLink><RouterLink to="/watchlist">自选</RouterLink><RouterLink to="/news">市场资讯</RouterLink>
        </nav>
        <nav v-if="section?.to === '/quant-strategies'" class="module-tools" aria-label="自动交易环境">
          <RouterLink to="/quant-strategies">OKX 模拟盘</RouterLink>
          <RouterLink v-if="currentUser.canTrade && !currentUser.readOnly" class="real-tab" to="/quant-real">OKX 实盘 · 真钱</RouterLink>
        </nav>
        <nav v-if="section?.to === '/system'" class="module-tools" aria-label="系统管理">
          <RouterLink to="/system">运行与通知</RouterLink><RouterLink to="/system/okx">OKX 交易凭证</RouterLink><RouterLink to="/system/llm">AI 服务</RouterLink>
        </nav>
        <RouterView />
      </main>
    </div>
  </div>
</template>
