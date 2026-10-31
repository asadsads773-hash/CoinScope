import { getCurrentUser } from './authSession.js'

// The server independently resolves ownership from the authenticated session.
export function paperAccountHeaders() {
  const accountId = getCurrentUser()?.accountId
  if (!accountId) throw new Error('登录会话已失效，请重新登录。')
  return { 'X-Paper-Account': accountId }
}
