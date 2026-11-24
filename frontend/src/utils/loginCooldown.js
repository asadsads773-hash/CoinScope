const edgeKey = 'coinscope.login.edgeRetryAt'

export function loginRetryDeadline(seconds, now = Date.now()) {
  if (typeof seconds !== 'number' && (typeof seconds !== 'string' || !/^\d+$/.test(seconds))) return 0
  const wait = Number(seconds)
  return Number.isSafeInteger(wait) && wait > 0 && wait <= 86400 ? now + wait * 1000 : 0
}

export function readEdgeLoginDeadline(now = Date.now()) {
  try {
    const deadline = Number(sessionStorage.getItem(edgeKey))
    return Number.isSafeInteger(deadline) && deadline > now && deadline - now <= 60000 ? deadline : 0
  } catch { return 0 }
}

export function saveEdgeLoginDeadline(deadline) {
  try {
    if (deadline) sessionStorage.setItem(edgeKey, String(deadline))
    else sessionStorage.removeItem(edgeKey)
  } catch { /* Waiting still works in memory with storage disabled. */ }
}

export function loginWaitLabel(seconds) {
  const minutes = Math.floor(seconds / 60), rest = seconds % 60
  return minutes ? `${minutes} 分 ${rest} 秒` : `${rest} 秒`
}
