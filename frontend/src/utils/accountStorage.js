import { getCurrentUser } from './authSession.js'

const legacyWatchlist = 'coinscope.watchlist'
const legacyPending = 'coinscope.watchlist.pending'
const legacyOwner = 'coinscope.watchlist.legacy-owner'

export function accountWatchlistKeys() {
  const accountId = getCurrentUser()?.accountId
  if (!accountId) throw new Error('登录会话已失效，请重新登录。')
  return { accountId, watchlist: `${legacyWatchlist}:${accountId}`, pending: `${legacyPending}:${accountId}` }
}

export function claimLegacyWatchlist(keys) {
  const claimed = localStorage.getItem(legacyOwner)
  if (claimed && claimed !== keys.accountId) return
  const saved = localStorage.getItem(legacyWatchlist)
  const pending = localStorage.getItem(legacyPending)
  if (saved === null && pending === null) return
  // Claim before copying: another signed-in account must never inherit these
  // visitor favourites or queued changes, including after a partial write.
  if (!claimed) localStorage.setItem(legacyOwner, keys.accountId)
  if (saved !== null && localStorage.getItem(keys.watchlist) === null) localStorage.setItem(keys.watchlist, saved)
  if (pending !== null && localStorage.getItem(keys.pending) === null) localStorage.setItem(keys.pending, pending)
}
