import axios from 'axios'
import { shallowRef } from 'vue'

// Only the browser's HttpOnly cookie authenticates requests. No login state is
// persisted in Web Storage; account details and the CSRF token stay in memory.
export const authSession = shallowRef({ user: null, csrfToken: '', configured: true, ready: false, error: '', loginRetryAfterSeconds: 0, loginUnlockAt: null })
const client = axios.create({ baseURL: '/api/auth', timeout: 12000, withCredentials: true, headers: { Accept: 'application/json' } })
let pendingSession
let redirecting = false
let channel

export function getCurrentUser() { return authSession.value.user }
export function getCsrfToken() { return authSession.value.csrfToken }

let sessionGeneration = 0

export function getSessionGeneration() { return sessionGeneration }

export function safeReturnPath(value) {
  if (typeof value !== 'string' || !value.startsWith('/') || value.startsWith('//') || /[\\\u0000-\u001f\u007f]/.test(value)) return '/'
  try {
    const path = new URL(value, 'https://coinscope.invalid')
    if (path.origin !== 'https://coinscope.invalid' || path.pathname === '/login' || path.pathname.startsWith('/login/')) return '/'
    return `${path.pathname}${path.search}${path.hash}`
  } catch { return '/' }
}

function applySession(data, newSession = false) {
  if (!data || typeof data.csrfToken !== 'string' || !data.csrfToken) throw new Error('登录服务响应不完整，请刷新后重试。')
  if (data.user && (typeof data.user.username !== 'string' || !/^[0-9a-f-]{36}$/i.test(data.user.accountId || ''))) throw new Error('账户信息不完整，请刷新后重试。')
  const previousAccountId = authSession.value.user?.accountId ?? null
  const nextAccountId = data.user?.accountId ?? null
  const tokenChanged = previousAccountId !== null
    && previousAccountId === nextAccountId
    && authSession.value.csrfToken !== ''
    && authSession.value.csrfToken !== data.csrfToken
  if (newSession || (nextAccountId !== null && previousAccountId !== nextAccountId) || tokenChanged) sessionGeneration += 1
  authSession.value = { user: data.user || null, csrfToken: data.csrfToken, configured: data.configured !== false, ready: true, error: '',
    loginRetryAfterSeconds: data.loginRetryAfterSeconds ?? 0, loginUnlockAt: data.loginUnlockAt ?? null }
  return authSession.value
}

export function refreshSession(force = false) {
  if (pendingSession) return pendingSession
  if (authSession.value.ready && !force) return Promise.resolve(authSession.value)
  pendingSession = client.get('/session').then(response => applySession(response.data)).catch(error => {
    authSession.value = { ...authSession.value, error: '登录服务暂时无法连接，请检查服务后重试。' }
    throw error
  }).finally(() => { pendingSession = undefined })
  return pendingSession
}

export async function login(username, password) {
  // Refresh before submission; never automatically replay a password or write.
  await refreshSession(true)
  const response = await client.post('/login', { username: username.trim(), password }, { headers: { 'X-CSRF-TOKEN': getCsrfToken() } })
  return applySession(response.data, true)
}

function clearSession() {
  sessionGeneration += 1
  authSession.value = { user: null, csrfToken: '', configured: authSession.value.configured, ready: false, error: '', loginRetryAfterSeconds: 0, loginUnlockAt: null }
  if (typeof window !== 'undefined') window.dispatchEvent(new Event('coinscope:session-ended'))
}

export function expireSession() {
  clearSession()
  if (typeof window === 'undefined' || redirecting || window.location.pathname === '/login') return
  redirecting = true
  const redirect = safeReturnPath(`${window.location.pathname}${window.location.search}${window.location.hash}`)
  window.location.replace(`/login?expired=1&redirect=${encodeURIComponent(redirect)}`)
}

export async function logout() {
  try {
    await client.post('/logout', {}, { headers: { 'X-CSRF-TOKEN': getCsrfToken() } })
  } catch (error) {
    if (error?.response?.status === 403) {
      // A timed-out session can fail CSRF before the logout handler. A safe
      // check also renews a stale token for a deliberate subsequent retry.
      const session = await refreshSession(true)
      if (session.user) throw error
    } else if (error?.response?.status !== 401) throw error
  }
  clearSession()
  channel?.postMessage('session-changed')
  window.location.replace('/login')
}

export function finishLogin(returnPath) {
  channel?.postMessage('session-changed')
  // A full navigation drops every previous view, Pinia store and queued task.
  window.location.replace(safeReturnPath(returnPath))
}

export function installSessionSync() {
  if (typeof window === 'undefined') return
  if (typeof BroadcastChannel !== 'undefined') {
    try {
      channel = new BroadcastChannel('coinscope.auth')
      channel.onmessage = () => { clearSession(); window.location.reload() }
    } catch { /* Focus checks remain available when cross-tab messaging is disabled. */ }
  }
  window.addEventListener('focus', async () => {
    const previous = getCurrentUser()?.accountId
    if (!previous || redirecting) return
    try {
      await refreshSession(true)
      if (!getCurrentUser()) expireSession()
      else if (getCurrentUser().accountId !== previous) { clearSession(); window.location.reload() }
    } catch { /* A network outage does not imply a server-side logout. */ }
  })
}
