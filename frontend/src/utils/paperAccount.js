import { createBrowserUuid } from './browserUuid.js'

const accountStorageKey = 'coinscope.paper.account-id'
const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
let accountId

// Shared owner identifier for manual trading and strategy controls. No credentials.
export function paperAccountHeaders() {
  if (!accountId) {
    let saved
    try {
      saved = localStorage.getItem(accountStorageKey)
    } catch {
      throw new Error('交易账户标识暂时无法保存，请允许浏览器使用本地存储后重试。')
    }
    if (uuidPattern.test(saved || '')) {
      accountId = saved
    } else {
      const candidate = createBrowserUuid()
      try {
        localStorage.setItem(accountStorageKey, candidate)
      } catch {
        throw new Error('交易账户标识暂时无法保存，请允许浏览器使用本地存储后重试。')
      }
      accountId = candidate
    }
  }
  return { 'X-Paper-Account': accountId }
}
