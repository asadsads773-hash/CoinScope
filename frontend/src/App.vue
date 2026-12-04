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
const navGroups = [
  { title: '工作台', items: [
    { label: '总览', to: '/', icon: 'dashboard' },
    { label: '自选', to: '/watchlist', icon: 'star' },
    { label: '市场研究', to: '/market-research', icon: 'chart' },
  ] },
  { title: '投资练习', items: [
    { label: '模拟盘量化', to: '/quant-strategies', icon: 'command' },
    { label: '候选策略', to: '/quant-candidates', icon: 'chart' },
    { label: '市场资讯', to: '/news', icon: 'compass' },
  ] },
  { title: '实盘', items: [
    { label: '实盘量化', to: '/quant-real', icon: 'chart' },
  ] },
  { title: '系统', operatorOnly: true, items: [
    { label: 'AI 服务', to: '/system/llm', icon: 'settings' },
  ] },
]
const visibleNavGroups = computed(() => navGroups.filter(group =>
  (!group.operatorOnly || currentUser.value?.canTrade === true)
  && (!currentUser.value?.readOnly || group.title !== '实盘')))
const pageTitle = computed(() => route.meta.label || '总览')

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

function toggleMobileSearch() {
  mobileSearchOpen.value = !mobileSearchOpen.value
  if (mobileSearchOpen.value) nextTick(() => searchField.value?.focus())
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
  mobileSearchOpen.value = true
  nextTick(() => searchField.value?.focus())
}

onMounted(() => document.addEventListener('keydown', focusSearch))
onBeforeUnmount(() => document.removeEventListener('keydown', focusSearch))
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
        <section v-for="group in visibleNavGroups" :key="group.title" class="nav-group">
          <div class="nav-heading">{{ group.title }}</div>
          <RouterLink v-for="item in group.items" :key="item.to" :to="item.to" class="nav-link" :class="{ 'nav-link-pending': item.badge }">
            <AppIcon :name="item.icon" />
            <span>{{ item.label }}</span>
            <small v-if="item.badge">{{ item.badge }}</small>
          </RouterLink>
        </section>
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
        <div class="breadcrumb"><span>工作台</span><i>/</i><strong>{{ pageTitle }}</strong></div>
        <form class="global-search" role="search" @submit.prevent="submitSearch">
          <AppIcon name="search" />
          <input ref="searchField" v-model="query" type="search" placeholder="搜索币种或交易对，如 BTC" aria-label="搜索币种或交易对" maxlength="33" autocomplete="off" spellcheck="false" :aria-invalid="Boolean(searchError)" :aria-describedby="searchError ? 'global-search-error' : undefined" @input="searchError = ''" />
          <button v-if="query" class="search-clear" type="button" aria-label="清除搜索" @click="clearSearch"><AppIcon name="close" /></button>
          <kbd v-else aria-hidden="true" title="按 / 搜索">/</kbd>
          <span v-if="searchError" id="global-search-error" class="search-error" role="alert">{{ searchError }}</span>
        </form>
      </header>
      <main id="main-content" class="page-content" tabindex="-1"><RouterView /></main>
    </div>
  </div>
</template>
