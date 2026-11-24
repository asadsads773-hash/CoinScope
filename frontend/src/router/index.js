import { createRouter, createWebHistory } from 'vue-router'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from '../utils/instruments'
import { resolveSearchedInstrument } from '../utils/instrumentAvailability.js'
import { refreshSession, safeReturnPath } from '../utils/authSession.js'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: () => import('../views/LoginView.vue'), meta: { label: '登录', public: true } },
    { path: '/', name: 'dashboard', component: () => import('../views/DashboardView.vue'), meta: { label: '总览' } },
    { path: '/markets', redirect: { name: 'dashboard' } },
    { path: '/markets/:instId', name: 'crypto-detail', component: () => import('../views/CryptoDetailView.vue'), meta: { label: '交易对详情' } },
    { path: '/watchlist', name: 'watchlist', component: () => import('../views/WatchlistView.vue'), meta: { label: '自选' } },
    { path: '/market-research', name: 'market-research', component: () => import('../views/MarketResearchView.vue'), meta: { label: '市场研究' } },
    { path: '/paper-trading', name: 'paper-trading', redirect: { name: 'watchlist' } },
    { path: '/quant-strategies', name: 'quant-strategies', component: () => import('../views/QuantStrategiesView.vue'), meta: { label: '量化策略' } },
    { path: '/news', name: 'news', component: () => import('../views/WorkspaceView.vue'), meta: { label: '市场资讯', section: 'news' } },
    { path: '/profile', name: 'profile', component: () => import('../views/WorkspaceView.vue'), meta: { label: '个人中心', section: 'profile' } },
  ],
  scrollBehavior: (to, from, savedPosition) => {
    if (savedPosition) return savedPosition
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
  if (to.name === 'crypto-detail' && isRemovedInstrument(to.params.instId)) return { name: 'dashboard' }
  if (to.name === 'crypto-detail') {
    const input = to.params.instId
    if (!isValidInstrument(normalizeInstId(input))) return { name: 'dashboard' }
    const instId = await resolveSearchedInstrument(input)
    if (instId !== input) return { name: 'crypto-detail', params: { instId }, query: to.query, replace: true }
  }
})

export default router
