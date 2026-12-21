const CREDENTIAL_STATES = new Set(['VERIFIED', 'FAILED', 'UNRESOLVED', 'UNCHECKED'])

function blankCredential(configured = false) {
  return {
    configured,
    checked: false,
    readable: false,
    state: 'UNCHECKED',
    permissions: [],
    tradePermission: false,
    accountLevel: null,
    positionMode: null,
    accountHint: null,
    checkedAt: null,
    lastSuccessAt: null,
    message: '尚未进行只读连接检查。',
  }
}

function blankStatus() {
  return { editable: false, demo: blankCredential(), real: blankCredential() }
}

export function credentialState(item) {
  if (CREDENTIAL_STATES.has(item?.state)) return item.state
  if (item?.checked === true) return item?.readable === true ? 'VERIFIED' : 'FAILED'
  return 'UNCHECKED'
}

export function credentialStateLabel(item) {
  switch (credentialState(item)) {
    case 'VERIFIED': return '正常'
    case 'FAILED': return '失败'
    case 'UNRESOLVED': return '待核对'
    default: return '未核验'
  }
}

export function credentialConnectionLabel(item) {
  switch (credentialState(item)) {
    case 'VERIFIED': return '正常'
    case 'FAILED': return '失败'
    case 'UNRESOLVED': return '待核对'
    default: return '未核验'
  }
}

export function credentialLastSuccessAt(item) {
  if (Number.isFinite(item?.lastSuccessAt)) return item.lastSuccessAt
  return credentialState(item) === 'VERIFIED' && Number.isFinite(item?.checkedAt) ? item.checkedAt : null
}

export function markCredentialFailure(status, name, kind, detail, at = Date.now()) {
  const base = status && typeof status === 'object' ? status : blankStatus()
  const current = base[name] && typeof base[name] === 'object' ? base[name] : blankCredential(true)
  const state = kind === 'TIMEOUT' ? 'UNRESOLVED' : 'FAILED'
  const reason = typeof detail === 'string' && detail.trim() ? ' ' + detail.trim() : ''
  return {
    ...base,
    [name]: {
      ...current,
      configured: current.configured !== false,
      checked: false,
      readable: false,
      state,
      permissions: [],
      tradePermission: false,
      accountLevel: null,
      positionMode: null,
      accountHint: null,
      checkedAt: Number.isFinite(at) ? at : Date.now(),
      lastSuccessAt: credentialLastSuccessAt(current),
      message: state === 'UNRESOLVED'
        ? '本次核验超时，结果待核对。'
        : '本次核验失败，待核对。' + reason,
    },
  }
}

export function mergeCredentialSnapshot(current, incoming, name) {
  if (!incoming || typeof incoming !== 'object' || !incoming[name]) return current
  if (!current || typeof current !== 'object') return incoming
  return {
    ...current,
    editable: typeof incoming.editable === 'boolean' ? incoming.editable : current.editable,
    [name]: incoming[name],
  }
}

export function createCredentialAttempts() {
  const versions = new Map()
  return {
    begin(name) {
      const id = (versions.get(name) || 0) + 1
      versions.set(name, id)
      return { name, id }
    },
    current(token) {
      return Boolean(token) && versions.get(token.name) === token.id
    },
  }
}

export function isTimeoutError(error) {
  return error?.code === 'ECONNABORTED'
    || error?.code === 'ETIMEDOUT'
    || error?.cause?.code === 'ETIMEDOUT'
    || /timeout/i.test(String(error?.message || ''))
}
