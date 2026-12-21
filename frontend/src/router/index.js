import { createRouter, createWebHistory } from 'vue-router'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from '../utils/instruments'
import { resolveSearchedInstrument } from '../utils/instrumentAvailability.js'
import { refreshSession, safeReturnPath } from '../utils/authSession.js'

const unifiedResearchQuery = to => to?.query?.asset ? { asset: to.query.asset } : {}

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: () => import('../views/LoginView.vue'), meta: { label: '登录', public: true } },
    { path: '/', name: 'dashboard', component: () => import('../views/Workbench.vue'), meta: { label: '交易工作台', variant:'A' } },
    { path: '/comparison', name: 'comparison', component: () => import('../views/Workbench.vue'), meta: { label: '四市场对比', variant:'B' } },
    { path: '/factors', name: 'factors', redirect: to => ({ name: 'quant-research', query: unifiedResearchQuery(to) }) },
    { path: '/overview', name: 'overview', component: () => import('../views/DashboardView.vue'), meta: { label: '总览' } },
    { path: '/markets', redirect: { name: 'dashboard' } },
    { path: '/markets/:instId', name: 'crypto-detail', component: () => import('../views/CryptoDetailView.vue'), meta: { label: '交易对详情' } },
    { path: '/watchlist', name: 'watchlist', component: () => import('../views/WatchlistView.vue'), meta: { label: '自选' } },
    { path: '/quant-research', name: 'quant-research', component: () => import('../views/QuantResearchView.vue'), meta: { label: '量化研究' } },
    { path: '/round-five', redirect: { name: 'quant-research', query: { tab: 'round-five' } } },
    { path: '/round-six', redirect: { name: 'quant-research', query: { tab: 'round-six' } } },
    { path: '/round-seven', redirect: { name: 'quant-research', query: { tab: 'round-seven' } } },
    { path: '/market-research', name: 'market-research', redirect: to => ({
      name: 'quant-research', query: unifiedResearchQuery(to), hash: to.hash,
    }) },
    { path: '/paper-trading', name: 'paper-trading', redirect: { name: 'watchlist' } },
    { path: '/system', name: 'system', component: () => import('../views/SystemView.vue'), meta: { label:'系统管理', operatorOnly:true } },
    { path: '/income', name: 'income', component: () => import('../views/IncomeView.vue'), meta: { label:'收益分析' } },
    { path: '/shadow', redirect: () => ({ name:'quant-strategies', query:{}, hash:'' }) },
    { path: '/quant-strategies', name: 'quant-strategies', component: () => import('../views/QuantStrategiesView.vue'), meta: { label: '模拟盘量化' } },
    { path: '/quant-real', name: 'quant-real', component: () => import('../views/QuantRealView.vue'), meta: { label: '实盘量化' } },
    { path: '/quant-candidates', name: 'quant-candidates', redirect: to => ({
      name: 'quant-research', query: unifiedResearchQuery(to), hash: to.hash,
    }) },
    { path: '/quant-fusion', name: 'quant-fusion', redirect: to => ({
      name: 'quant-research', query: unifiedResearchQuery(to), hash: to.hash,
    }) },
    { path: '/news', name: 'news', component: () => import('../views/NewsView.vue'), meta: { label: '市场资讯' } },
    { path: '/system/llm', name: 'ai-connections', component: () => import('../views/AiConnectionsView.vue'), meta: { label: 'AI 服务', operatorOnly: true } },
    { path: '/system/okx', name: 'okx-connections', component: () => import('../views/OkxConnectionsView.vue'), meta: { label: 'OKX 凭证', operatorOnly: true } },
    { path: '/profile', name: 'profile', component: () => import('../views/WorkspaceView.vue'), meta: { label: '个人中心', section: 'profile' } },
  ],
  scrollBehavior: (to, from, savedPosition) => {
    if (savedPosition) return savedPosition
    if (['quant-strategies', 'quant-real'].includes(to.name) && to.hash === '#strategy-setup') return { el: '#strategy-setup' }
    if (to.name === 'factors' && to.hash) return { el: to.hash, top: 96 }
    if (to.name === 'quant-research') {
      if (to.query.tab === 'factors' && to.hash === '#factor-scan-title') return { el: to.hash, top: 96 }
      if (to.query.tab === 'candidates' && ['#btc-breakout-events', '#btc-fusion', '#btc-monthly-review', '#candidate-settings'].includes(to.hash)) {
        return { el: to.hash, top: 84 }
      }
      if (to.query.tab !== from.query.tab || to.hash !== from.hash) return { top: 0 }
    }
    // Date and period changes stay in the same view, including chart selection.
    return to.path === from.path ? false : { top: 0 }
  },
})

router.beforeEach(async to => {
  let session
  try { session = await refreshSession() } catch {
    if (to.name !== 'login') return { name: 'login', query: { redirect: to.fullPath }, replace: true }
    return
  }
  if (!session.user && to.name !== 'login') return { name: 'login', query: { redirect: to.fullPath }, replace: true }
  if (session.user && to.name === 'login') return { path: safeReturnPath(to.query.redirect), replace: true }
  if (to.meta?.operatorOnly && session.user?.canTrade !== true) return { name: 'dashboard', replace: true }
  if (to.hash === '#plan-shadow' || to.query?.env === 'shadow') {
    return { name:'quant-strategies', query:{}, hash:'', replace:true }
  }
  if (to.name === 'income' && session.user?.canTrade !== true && session.user?.canTradeDemo !== true) return { name:'dashboard', replace:true }
  if ((session.user?.readOnly || session.user?.canTrade !== true) && to.name === 'quant-real') return { name: 'quant-strategies', replace: true }
  if (to.name === 'crypto-detail' && isRemovedInstrument(to.params.instId)) return { name: 'dashboard' }
  if (to.name === 'crypto-detail') {
    const input = to.params.instId
    if (!isValidInstrument(normalizeInstId(input))) return { name: 'dashboard' }
    const instId = await resolveSearchedInstrument(input)
    if (instId !== input) return { name: 'crypto-detail', params: { instId }, query: to.query, replace: true }
  }
})

export default router
