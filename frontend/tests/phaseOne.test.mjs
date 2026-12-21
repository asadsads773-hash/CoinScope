import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  healthAlerts,
  isAccountSnapshot,
  isCredentialStatus,
  orderStatusLabel,
  permissionLabel,
  statusLabel,
} from '../src/utils/phaseOne.js'

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8')

const account = (environment = 'DEMO') => ({
  environment,
  at: 1797566400000,
  connection: { environment, connected: true },
  account: { equity: 200, available: 180, frozen: 0, unrealizedPnl: 0, valuationComplete: true },
  positions: [{ instId: 'BTC-USDT-SWAP', volume: 1, quoteTime: '2026-12-18T04:00:00Z' }],
  pending: [{ orderId: '1', direction: 'LONG', status: 'PARTTRADED', updatedAt: '2026-12-18T04:00:00Z' }],
})

const health = () => ({
  at: 1797566400000,
  sampledAt: 1797566400000,
  started: 1797562800000,
  status: 'HEALTHY',
  version: '1.0.0',
  components: {
    database: { status: 'UP', checkedAt: 1797566400000 },
    market: { status: 'UP', checkedAt: 1797566400000 },
    runner: { status: 'UP', checkedAt: 1797566400000 },
    tasks: {
      status: 'UP',
      items: [{ id: 'strategy-demo', label: '模拟盘策略轮询', status: 'UP' }],
    },
  },
})

test('account snapshots reject environment mixing, disconnects and invalid rows', () => {
  assert.equal(isAccountSnapshot(account(), 'demo'), true)
  assert.equal(isAccountSnapshot({
    ...account(),
    pending: [{ orderId: '2', instId: 'BTC-USDT-SWAP', direction: 'UNKNOWN', status: 'NEEDS_RECONCILIATION' }],
  }, 'demo'), true)
  assert.equal(isAccountSnapshot(account('REAL'), 'demo'), false)
  assert.equal(isAccountSnapshot({ ...account(), connection: { environment: 'DEMO', connected: false } }, 'demo'), false)
  assert.equal(isAccountSnapshot({ ...account(), at: null }, 'demo'), false)
  assert.equal(isAccountSnapshot({ ...account(), positions: [{ volume: null }] }, 'demo'), false)
  assert.equal(isAccountSnapshot({ ...account(), pending: [{ direction: 'UNKNOWN' }] }, 'demo'), false)
})

test('health alerts distinguish missing database, market, runner and stale tasks', () => {
  const data = health()
  data.status = 'DEGRADED'
  data.components.database.status = 'DOWN'
  data.components.database.message = '数据库连接失败。'
  data.components.market.status = 'STALE'
  data.components.market.message = '行情已过期。'
  data.components.runner.status = 'DOWN'
  data.components.runner.message = '量化服务不可用。'
  data.components.tasks.items[0].status = 'STALE'
  data.components.tasks.items[0].message = '心跳已过期。'
  assert.deepEqual(healthAlerts(data, {
    editable: true,
    demo: { configured: true, checked: true, permissions: [] },
    real: { configured: false, checked: false, permissions: [] },
  }), [
    '数据库连接失败。',
    '行情已过期。',
    '量化服务不可用。',
    '模拟盘策略轮询：心跳已过期。',
  ])
  assert.deepEqual(healthAlerts(null, null), [
    '后端健康信息不可用，请检查服务和登录状态。',
    'OKX 凭证配置状态不可用，请检查服务和操作权限。',
  ])
})

test('credential and order labels expose status without leaking raw credential fields', () => {
  assert.equal(isCredentialStatus({
    editable: true,
    demo: { configured: true, checked: true, permissions: ['read_only'] },
    real: { configured: false, checked: false, permissions: [] },
  }), true)
  assert.equal(statusLabel('STALE'), '已过期')
  assert.equal(orderStatusLabel('PARTTRADED'), '部分成交')
  assert.equal(permissionLabel('read_only'), '只读')
  assert.equal(orderStatusLabel('NEW_EXCHANGE_STATE'), 'NEW_EXCHANGE_STATE')
})

test('phase one pages render required telemetry, account rows and verification controls', () => {
  const system = read('../src/views/SystemView.vue')
  for (const text of ['当前版本', '采样时间', '数据库', '行情源', '任务心跳', '最近成功', '只读核验']) {
    assert.match(system, new RegExp(text))
  }
  const accountView = read('../src/components/AccountDesk.vue')
  for (const text of ['orderStatusLabel', 'quoteTime', 'updatedAt', '平均价', '当前无持仓、无活动委托', 'reload-token',
    'needsReconciliation', 'truncationNote', '不能当作已成交或空委托', 'pendingLimitReached', 'historyLimitReached',
    '不能视为空委托', '不能确认账户为空']) {
    if (text === '平均价') assert.match(accountView, /成交均价|均价/)
    else assert.match(accountView, new RegExp(text))
  }
  assert.match(read('../src/utils/phaseOne.js'), /NEEDS_RECONCILIATION:\s*'待核对'/)
  const credentials = read('../src/views/OkxConnectionsView.vue')
  for (const text of ["/verify", 'permissions', 'accountHint', '只读连接', 'type="password"']) {
    assert.match(credentials, new RegExp(text.replace('/', '\\/')))
  }
  const template = credentials.match(/<template>([\s\S]*?)<\/template>/)?.[1] || ''
  assert.doesNotMatch(template, /\{\{\s*form(?:\.|\[|\[.*Key)/)
  const income = read('../src/components/QuantIncomePanel.vue')
  assert.match(income, /reloadToken/)
  assert.match(income, /watch\(\(\) => props\.reloadToken/)
})
