const statusText = {
  UP: '正常',
  HEALTHY: '全部正常',
  DEGRADED: '部分异常',
  STALE: '已过期',
  DOWN: '不可用',
  UNKNOWN: '未核验',
  DISABLED: '未启用',
}

const orderText = {
  NOTTRADED: '未成交',
  PARTTRADED: '部分成交',
  ALLTRADED: '已成交',
  CANCELLED: '已撤销',
  NEEDS_RECONCILIATION: '待核对',
}

const permissionText = {
  read_only: '只读',
  trade: '交易',
  withdraw: '提现',
}

export function statusLabel(value) {
  return statusText[value] || value || '未知'
}

export function orderStatusLabel(value) {
  return orderText[value] || value || '未知'
}

export function permissionLabel(value) {
  return permissionText[value] || value || '未知'
}

export function isAccountSnapshot(data, environment) {
  return data?.environment === String(environment).toUpperCase()
    && data?.connection?.environment === data.environment
    && Number.isFinite(data.at)
    && data.connection.connected === true
    && Array.isArray(data.pending)
    && Array.isArray(data.positions)
    && data.account
    && data.positions.every(item => Number.isFinite(item.volume))
    && data.pending.every(item => ['LONG', 'SHORT'].includes(item.direction)
      || item.status === 'NEEDS_RECONCILIATION')
}

export function isHealthSnapshot(data) {
  const components = data?.components
  return Number.isFinite(data?.at)
    && Number.isFinite(data?.started)
    && Number.isFinite(data?.sampledAt)
    && typeof data?.status === 'string'
    && typeof data?.version === 'string'
    && data.version.length > 0
    && ['database', 'market', 'runner', 'tasks'].every(key => typeof components?.[key]?.status === 'string')
    && Array.isArray(components.tasks.items)
}

export function isCredentialStatus(data) {
  const states = ['VERIFIED', 'FAILED', 'UNRESOLVED', 'UNCHECKED']
  return typeof data?.editable === 'boolean'
    && ['demo', 'real'].every(key => typeof data?.[key]?.configured === 'boolean'
      && typeof data?.[key]?.checked === 'boolean'
      && (data?.[key]?.state === undefined || states.includes(data[key].state))
      && (data?.[key]?.lastSuccessAt === undefined || data?.[key]?.lastSuccessAt === null
        || Number.isFinite(data[key].lastSuccessAt))
      && Array.isArray(data?.[key]?.permissions))
}

export function healthAlerts(health, venues) {
  const alerts = []
  if (!health) alerts.push('后端健康信息不可用，请检查服务和登录状态。')
  else {
    if (health.message) alerts.push(health.message)
    const components = health.components || {}
    if (components.database?.status !== 'UP') alerts.push(components.database?.message || '数据库状态未核验。')
    if (components.market?.status !== 'UP') alerts.push(components.market?.message || '行情状态未核验。')
    if (components.runner?.status !== 'UP') alerts.push(components.runner?.message || '量化运行服务状态未核验。')
    for (const task of components.tasks?.items || []) {
      if (task.status !== 'UP') alerts.push(`${task.label || task.id}：${task.message || statusLabel(task.status)}`)
    }
  }
  if (!venues) alerts.push('OKX 凭证配置状态不可用，请检查服务和操作权限。')
  else if (!venues.demo.configured) alerts.push('模拟盘尚未配置 API 凭证，无法读取交易所账单。')
  return [...new Set(alerts)]
}
