import test from 'node:test'
import assert from 'node:assert/strict'
import {
  auditRows, budgetSummary, clipText, costLabel, newIdempotencyKey, requestMeta,
} from '../src/utils/aiAudit.js'

test('AI budget and cost never turn unknown values into zero', () => {
  assert.equal(costLabel({ status: 'UNKNOWN', amountUsd: null }),
    '费用未知：原因未提供，按预留上限占用')
  assert.equal(costLabel({ status: 'UNKNOWN', amountUsd: null, reason: '供应商账单尚未返回' }),
    '费用未知：供应商账单尚未返回')
  assert.match(costLabel({ status: 'UNKNOWN', amountUsd: null, errorCode: 'ABNORMAL_USAGE' }),
    /供应商用量异常.*ABNORMAL_USAGE/)
  assert.equal(costLabel({ status: 'UNKNOWN', amountUsd: null, recoveryState: 'DISPATCHED_UNKNOWN' }),
    '费用未知：崩溃恢复结果未知')
  assert.equal(costLabel({ status: 'REJECTED', amountUsd: null }), '未扣费（预算拒绝）')
  assert.equal(costLabel({ status: 'ZERO', amountUsd: 0 }), '未扣费')
  assert.match(costLabel({ status: 'KNOWN', amountUsd: 0.0123 }), /0\.0123/)
  assert.equal(budgetSummary({ limitUsd: 'bad', committedUsd: 0 }), null)
  const budget = budgetSummary({
    month: '2026-12', timezone: 'UTC', currency: 'USD', limitUsd: 0,
    committedUsd: 0, reservedUsd: 0, availableUsd: 0, maxCallCostUsd: 0.25,
    circuitOpen: true, circuitReason: 'MONTHLY_LIMIT_EXCEEDED',
  })
  assert.equal(budget.paidCallsDisabled, true)
  assert.equal(budget.circuitOpen, true)
  assert.equal(budget.circuitReason, 'MONTHLY_LIMIT_EXCEEDED')
})

test('AI request metadata separates cache source, current call and fee without private input', () => {
  const meta = requestMeta({
    requestId: 'request-current', status: 'OVER_RESERVATION', cacheHit: true, degraded: true,
    sourceRequestId: 'request-original', prompt: 'private-input', text: 'current result',
    recoveryState: 'DISPATCHED_UNKNOWN', circuitOpen: true, overReservation: true, quotaLimited: true,
    usage: { inputTokens: 0, outputTokens: 0, totalTokens: 0 },
    cost: { status: 'UNKNOWN', amountUsd: null },
  })
  assert.equal(meta.requestId, 'request-current')
  assert.equal(meta.sourceRequestId, 'request-original')
  assert.deepEqual(meta.currentCall, {
    requestId: 'request-current', status: 'OVER_RESERVATION', cacheHit: true, degraded: true,
    replayed: false, result: 'current result',
  })
  assert.equal(meta.degraded, true)
  assert.equal(meta.costReason, '崩溃恢复结果未知')
  assert.equal(meta.cost, '费用未知：崩溃恢复结果未知')
  assert.equal(meta.circuitOpen, true)
  assert.ok(meta.accountingStates.includes('付费调度已熔断'))
  assert.ok(meta.accountingStates.includes('超预留：费用超过预留上限'))
  assert.ok(meta.accountingStates.includes('供应商配额限制'))
  assert.ok(meta.accountingStates.includes('崩溃恢复结果未知'))
  assert.equal(JSON.stringify(meta).includes('private-input'), false)
})

test('audit rows keep current call, cache origin, fee reason and limit states distinct', () => {
  const rows = auditRows({ requests: [{
    requestId: 'request-current', action: 'ANALYZE', model: 'fixture-model', status: 'OVER_RESERVATION',
    createdAt: '2026-12-18T10:00:00Z', costStatus: 'UNKNOWN', costUsd: null,
    errorCode: 'ABNORMAL_USAGE', sourceRequestId: 'request-original',
    usage: { totalTokens: null }, cacheHit: true, degraded: true,
    inputPreview: '[已脱敏] safe', resultPreview: 'x'.repeat(400), rawInput: 'never displayed',
  }] })
  assert.equal(rows.length, 1)
  assert.equal(rows[0].sourceRequestId, 'request-original')
  assert.equal(rows[0].currentCall.requestId, 'request-current')
  assert.equal(rows[0].currentCall.status, 'OVER_RESERVATION')
  assert.equal(rows[0].cost, '费用未知：供应商用量异常（ABNORMAL_USAGE）')
  assert.equal(rows[0].costReason, '供应商用量异常（ABNORMAL_USAGE）')
  assert.ok(rows[0].accountingStates.includes('超预留：费用超过预留上限'))
  assert.equal(rows[0].usageTotal, null)
  assert.equal(rows[0].rawInput, undefined)
  assert.equal(clipText(rows[0].resultPreview, 20).endsWith('…'), true)
  assert.ok(newIdempotencyKey('test').length <= 128)
})
