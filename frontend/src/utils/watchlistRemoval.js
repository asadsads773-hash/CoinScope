import { instrumentMarketType } from './instruments.js'

export function confirmWatchlistRemoval(instId) {
  return window.confirm(`确认将 ${instId}（${instrumentMarketType(instId)}）移出自选？

同步到服务器后，若没有其他账号收藏此品种，服务器将永久删除此品种已保存的 K 线、最新行情和资金费率快照，以及历史回补断点。若其他账号仍收藏，则保留这些数据。

此操作不会删除另一市场的行情、交易订单或策略。`)
}

export function watchlistRemovalFeedback(instId) {
  return `${instId} 已从当前浏览器的自选移除。`
}
