import axios from 'axios'
import { expireSession, getCsrfToken, getCurrentUser, refreshSession } from './authSession.js'

const api = axios.create({
  baseURL: '/api',
  timeout: 12000,
  withCredentials: true,
  headers: { Accept: 'application/json' },
})

api.interceptors.request.use(config => {
  const accountId = config.headers.get('X-Session-Account') || config.headers.get('X-Paper-Account') || getCurrentUser()?.accountId
  if (!accountId) throw new Error('登录会话已失效，请重新登录。')
  config.headers.set('X-Session-Account', accountId)
  if (!['get', 'head', 'options'].includes((config.method || 'get').toLowerCase())) {
    const token = getCsrfToken()
    if (!token) throw new Error('登录会话尚未就绪，请刷新后重试。')
    config.headers.set('X-CSRF-TOKEN', token)
  }
  return config
})

api.interceptors.response.use(response => response, async error => {
  if (error?.response?.status === 401) expireSession()
  if (error?.response?.status === 403) {
    // Expired sessions may fail CSRF before authentication. Check with a safe
    // read, then report the original write error without ever replaying it.
    try { if (!(await refreshSession(true)).user) expireSession() } catch { /* Keep the original failure. */ }
  }
  return Promise.reject(error)
})

export default api
