import test from 'node:test'
import assert from 'node:assert/strict'

import { normalizeResearchJobStatusResponse } from '../src/utils/researchJobs.ts'

const schedule = {
  instId: 'BTC-USDT-SWAP',
  bar: '4H',
  lastClosedAt: null,
  lastAttemptAt: null,
  lastSuccessAt: null,
  lastJobId: null,
  lastError: null,
}

test('disabled research status with omitted queue and heartbeat fields normalizes as unknown', () => {
  const normalized = normalizeResearchJobStatusResponse({
    enabled: false,
    jobsEnabled: false,
    scheduleEnabled: false,
    configured: false,
    service: { available: false, error: 'DISABLED' },
    schedule,
    checkedAt: '2026-12-18T10:00:12Z',
  })

  assert.equal(normalized.service.available, false)
  assert.equal(normalized.service.error, 'DISABLED')
  assert.equal(normalized.service.queueLength, null)
  assert.equal(normalized.service.oldestWaitingSeconds, null)
  assert.equal(normalized.service.workerHeartbeatAgeSeconds, null)
  assert.equal(normalized.service.workerHealthy, null)
})

test('available research status still rejects a missing queue count', () => {
  assert.throws(() => normalizeResearchJobStatusResponse({
    enabled: true,
    jobsEnabled: true,
    scheduleEnabled: false,
    configured: true,
    service: { available: true, workerHealthy: true, oldestWaitingSeconds: 0 },
    schedule,
    checkedAt: '2026-12-18T10:00:12Z',
  }), /研究服务可用时缺少队列或 Worker 状态/)
})
