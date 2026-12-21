import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  isTerminalResearchJobStatus,
  normalizeResearchJob,
  normalizeResearchJobCancelResponse,
  normalizeResearchJobList,
  normalizeResearchJobStatusResponse,
  normalizeResearchJobSubmitResponse,
  researchJobStatusLabel,
  researchSubscriptionLabel,
} from '../src/utils/researchJobs.ts'
import { createResearchJobsController } from '../src/utils/researchJobsPanel.ts'

const NOW = '2026-12-18T10:00:00.000Z'
const DIGEST = `sha256:${'a'.repeat(64)}`
const KEY = 'web-key-00000001'

const job = (overrides = {}) => ({
  jobId: 'job-1',
  jobType: 'BTC_MARKET_STATE_4H',
  instId: 'BTC-USDT-SWAP',
  bar: '4H',
  status: 'QUEUED',
  progress: 0,
  attempt: 0,
  maxAttempts: 3,
  idempotencyKey: KEY,
  inputDigest: DIGEST,
  algorithmVersion: 'btc-4h-market-state-v1',
  createdAt: NOW,
  startedAt: null,
  finishedAt: null,
  cancelRequested: false,
  dataRange: { start: '2026-12-17T00:00:00.000Z', end: NOW },
  parameters: { market: 'BTC-USDT-SWAP', timeframe: '4H', candleCount: 300 },
  result: null,
  error: null,
  ...overrides,
})

const submitResponse = (overrides = {}) => ({
  jobId: 'job-1',
  status: 'QUEUED',
  jobType: 'BTC_MARKET_STATE_4H',
  instId: 'BTC-USDT-SWAP',
  bar: '4H',
  idempotencyKey: KEY,
  inputDigest: DIGEST,
  algorithmVersion: 'btc-4h-market-state-v1',
  createdAt: NOW,
  reused: false,
  ...overrides,
})

const statusResponse = (overrides = {}) => ({
  enabled: true,
  jobsEnabled: true,
  scheduleEnabled: false,
  configured: true,
  service: {
    available: true,
    service: 'coinscope-research-api',
    version: '0.1.0',
    queueLength: 2,
    oldestWaitingSeconds: 37,
    workerHeartbeatAt: NOW,
    workerHeartbeatAgeSeconds: 12,
    workerHealthy: true,
    lastSuccessAt: NOW,
    error: null,
  },
  schedule: {
    instId: 'BTC-USDT-SWAP',
    bar: '4H',
    lastClosedAt: NOW,
    lastAttemptAt: null,
    lastSuccessAt: null,
    lastJobId: null,
    lastError: null,
  },
  checkedAt: NOW,
  ...overrides,
})

const disabledStatus = () => statusResponse({
  enabled: false,
  jobsEnabled: false,
  configured: false,
  service: {
    available: false,
    service: null,
    version: null,
    queueLength: null,
    oldestWaitingSeconds: null,
    workerHeartbeatAt: null,
    workerHeartbeatAgeSeconds: null,
    workerHealthy: null,
    lastSuccessAt: null,
    error: 'DISABLED',
  },
})

const memoryStorage = () => {
  const map = new Map()
  return {
    getItem: key => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => map.set(key, String(value)),
    removeItem: key => map.delete(key),
    raw: () => Object.fromEntries(map),
  }
}

const wait = async (condition, label, timeout = 1000) => {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    if (condition()) return
    await new Promise(resolve => setTimeout(resolve, 2))
  }
  throw new Error(`timed out waiting for ${label}`)
}

function harness(handler, extra = {}) {
  const calls = []
  const subscriptions = []
  const unsubscribed = []
  const scope = { value: { username: 'admin', accountId: 'acct-1' } }
  const storage = extra.storage ?? memoryStorage()
  const controller = createResearchJobsController({
    request: async (method, path, body, options) => {
      calls.push({ method, path, body, options })
      return handler(method, path, body, options, calls)
    },
    scope: () => scope.value,
    storage,
    randomKey: () => KEY,
    subscribe: options => {
      subscriptions.push(options)
      return () => unsubscribed.push(options.jobId)
    },
    ...extra,
  })
  return { controller, calls, subscriptions, unsubscribed, scope, storage }
}

test('job validators reject incomplete payloads and never coerce missing values', () => {
  assert.equal(normalizeResearchJob(job()).jobId, 'job-1')
  assert.equal(isTerminalResearchJobStatus('SUCCEEDED'), true)
  assert.equal(isTerminalResearchJobStatus('CANCELED'), true)
  assert.equal(isTerminalResearchJobStatus('RUNNING'), false)
  assert.equal(researchJobStatusLabel('RUNNING'), '运行中')
  assert.equal(researchSubscriptionLabel('polling'), '只读轮询')

  assert.throws(() => normalizeResearchJob(job({ jobId: '' })))
  assert.throws(() => normalizeResearchJob(job({ status: 'WEIRD' })))
  assert.throws(() => normalizeResearchJob(job({ progress: undefined })))
  assert.throws(() => normalizeResearchJob(job({ progress: 120 })))
  assert.throws(() => normalizeResearchJob(job({ createdAt: 'not-a-date' })))
  assert.throws(() => normalizeResearchJob(job({ attempt: 1.5 })))
  assert.throws(() => normalizeResearchJob(job({ error: { message: '缺少错误码' } })))
  assert.throws(() => normalizeResearchJob(job({ dataRange: { start: NOW } })))

  assert.throws(() => normalizeResearchJobList({ count: 0 }))
  assert.equal(normalizeResearchJobList({ jobs: [job()], count: 1, idempotencyKey: KEY }).jobs.length, 1)

  assert.equal(normalizeResearchJobSubmitResponse(submitResponse()).reused, false)
  assert.equal(normalizeResearchJobSubmitResponse(submitResponse({ reused: true })).reused, true)
  assert.throws(() => normalizeResearchJobSubmitResponse({ ...submitResponse(), jobId: undefined }))

  const cancelled = normalizeResearchJobCancelResponse({
    jobId: 'job-1', accepted: true, status: 'CANCEL_REQUESTED', cancelRequested: true, at: NOW,
  })
  assert.equal(cancelled.cancelRequested, true)
  assert.throws(() => normalizeResearchJobCancelResponse({ jobId: 'job-1', status: 'BROKEN' }))
})

test('research status validator distinguishes enabled, stale and disabled workers', () => {
  const active = normalizeResearchJobStatusResponse(statusResponse())
  assert.equal(active.service.queueLength, 2)
  assert.equal(active.service.workerHealthy, true)
  assert.equal(active.schedule.closingGapCount, null)
  assert.equal(active.schedule.skippedCount, null)
  assert.equal(normalizeResearchJobStatusResponse(disabledStatus()).service.available, false)
  assert.equal(normalizeResearchJobStatusResponse(disabledStatus()).service.error, 'DISABLED')
  const stale = normalizeResearchJobStatusResponse(statusResponse({
    service: { ...statusResponse().service, workerHealthy: false, workerHeartbeatAgeSeconds: 120 },
  }))
  assert.equal(stale.service.workerHealthy, false)

  const missingQueue = statusResponse()
  delete missingQueue.service.queueLength
  assert.throws(() => normalizeResearchJobStatusResponse(missingQueue))
  const unavailableWithoutNumbers = statusResponse({
    service: { ...statusResponse().service, available: false, queueLength: null, oldestWaitingSeconds: null, workerHealthy: null, error: 'UNAVAILABLE' },
  })
  assert.equal(normalizeResearchJobStatusResponse(unavailableWithoutNumbers).service.error, 'UNAVAILABLE')
  assert.throws(() => normalizeResearchJobStatusResponse({ ...statusResponse(), checkedAt: null }))
})

test('research status keeps intake, claim, clock anomaly and closing-gap states separate', () => {
  const future = normalizeResearchJobStatusResponse(statusResponse({
    checkedAt: '2026-12-18T10:00:00.000Z',
    service: {
      ...statusResponse().service,
      intakeEnabled: true,
      claimEnabled: true,
      claimState: 'OPEN',
      queueState: 'READY',
      executableQueueLength: 1,
      workerHeartbeatState: 'FUTURE',
      workerHeartbeatAt: '2026-12-18T10:05:00.000Z',
      workerHeartbeatAgeSeconds: 12,
      workerHealthy: true,
      workerClockSkew: false,
    },
    schedule: {
      ...statusResponse().schedule,
      pendingCount: 2,
      skippedCount: 3,
      closingGapCount: 2,
      lastGapAt: NOW,
      maxCatchUpBuckets: 6,
      pendingBuckets: [{
        instId: 'BTC-USDT-SWAP', bar: '4H', status: 'PENDING', attempts: 2,
        closedAt: NOW, lastAttemptAt: NOW, updatedAt: NOW, reason: 'DATA_NOT_READY', jobId: null,
      }],
      skippedBuckets: [],
    },
  }))
  assert.equal(future.service.workerClockSkew, true)
  assert.equal(future.service.workerHeartbeatValid, false)
  assert.equal(future.service.workerHealthy, false)
  assert.equal(future.service.workerHeartbeatAgeSeconds, null)
  assert.equal(future.service.claimState, 'OPEN')
  assert.equal(future.service.queueState, 'READY')
  assert.equal(future.service.executableQueueLength, 1)
  assert.equal(future.schedule.closingGapCount, 2)
  assert.equal(future.schedule.pendingBuckets[0].reason, 'DATA_NOT_READY')

  const paused = normalizeResearchJobStatusResponse(statusResponse({
    service: {
      ...statusResponse().service,
      intakeEnabled: true,
      claimEnabled: false,
      claimState: 'PAUSED',
      workerHeartbeatValid: true,
      workerClockSkew: false,
      workerHealthy: true,
    },
  }))
  assert.equal(paused.service.workerHeartbeatValid, true)
  assert.equal(paused.service.claimEnabled, false)
  assert.equal(paused.service.workerHealthy, false)
})

test('submit sends one idempotent write, then opens a subscription for the accepted task', async () => {
  const { controller, calls, subscriptions, storage } = harness((method, path) => {
    if (method === 'POST' && path === '/quant/research/jobs') {
      return { status: 202, data: submitResponse() }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: job({ status: 'RUNNING', progress: 10, startedAt: NOW, attempt: 1 }) }
    }
    return { status: 404, data: {} }
  })
  await controller.submit()

  const posts = calls.filter(call => call.method === 'POST')
  assert.equal(posts.length, 1)
  assert.equal(posts[0].body.idempotencyKey, KEY)
  assert.equal(posts[0].options.headers['Idempotency-Key'], KEY)
  assert.equal(posts[0].body.jobType, 'MARKET_STATE_4H')
  assert.equal(posts[0].body.instId, 'BTC-USDT-SWAP')
  assert.equal(posts[0].body.bar, '4H')
  assert.deepEqual(posts[0].body.parameters, { market: 'BTC-USDT-SWAP', timeframe: '4H', candleCount: 300 })

  const state = controller.getState()
  assert.equal(state.selected.jobId, 'job-1')
  assert.equal(state.selected.status, 'RUNNING')
  assert.equal(state.pendingKey, '')
  assert.equal(subscriptions.length, 1)
  assert.equal(subscriptions[0].jobId, 'job-1')
  assert.equal(subscriptions[0].environment, 'DEMO')
  assert.equal(subscriptions[0].accountId, 'acct-1')
  assert.ok(Object.values(storage.raw()).some(value => value.includes('"lastJobId":"job-1"')))
  assert.ok(!Object.values(storage.raw()).some(value => value.includes('pendingKey')))
  controller.dispose()
})

test('a replayed idempotency key reports the original task instead of submitting again', async () => {
  const { controller, calls } = harness((method, path) => {
    if (method === 'POST' && path === '/quant/research/jobs') {
      return { status: 200, data: submitResponse({ reused: true }) }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: job({ status: 'SUCCEEDED', progress: 100, finishedAt: NOW }) }
    }
    return { status: 404, data: {} }
  })
  await controller.submit()
  assert.equal(calls.filter(call => call.method === 'POST').length, 1)
  assert.equal(controller.getState().selected.jobId, 'job-1')
  assert.match(controller.getState().notice, /找回/)
  controller.dispose()
})

test('submit timeout looks up the idempotency key and never posts twice', async () => {
  const { controller, calls } = harness((method, path) => {
    if (method === 'POST' && path === '/quant/research/jobs') throw new Error('socket timeout')
    if (method === 'GET' && path.startsWith('/quant/research/jobs?')) {
      return { status: 200, data: { jobs: [job({ status: 'RUNNING', progress: 5 })], count: 1, idempotencyKey: KEY } }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: job({ status: 'RUNNING', progress: 5 }) }
    }
    return { status: 404, data: {} }
  })
  await controller.submit()

  assert.equal(calls.filter(call => call.method === 'POST').length, 1)
  const lookup = calls.find(call => call.method === 'GET' && call.path.includes('idempotencyKey='))
  assert.ok(lookup)
  assert.ok(lookup.path.includes(encodeURIComponent(KEY)))
  assert.equal(controller.getState().selected.jobId, 'job-1')
  assert.equal(controller.getState().pendingKey, '')
  assert.match(controller.getState().notice, /找回/)
  controller.dispose()
})

test('unknown submit outcome keeps the key, blocks a blind resend and recovers on demand', async () => {
  let created = false
  const { controller, calls, storage } = harness((method, path) => {
    if (method === 'POST' && path === '/quant/research/jobs') {
      return { status: 504, data: { status: 504, detail: '提交结果未知，请按幂等键查询找回，系统不会自动重发。', idempotencyKey: KEY } }
    }
    if (method === 'GET' && path.startsWith('/quant/research/jobs?')) {
      return {
        status: 200,
        data: created
          ? { jobs: [job({ status: 'RUNNING', progress: 30 })], count: 1, idempotencyKey: KEY }
          : { jobs: [], count: 0, idempotencyKey: KEY },
      }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: job({ status: 'RUNNING', progress: 30 }) }
    }
    return { status: 404, data: {} }
  })
  await controller.submit()

  assert.equal(calls.filter(call => call.method === 'POST').length, 1)
  assert.equal(controller.getState().pendingKey, KEY)
  assert.equal(controller.getState().selected, null)
  assert.match(controller.getState().error, /不会自动重发/)
  assert.ok(Object.values(storage.raw()).some(value => value.includes(KEY)))

  created = true
  const recovered = await controller.recoverByKey(KEY)
  assert.equal(recovered, true)
  assert.equal(calls.filter(call => call.method === 'POST').length, 1)
  assert.equal(controller.getState().selected.jobId, 'job-1')
  assert.equal(controller.getState().pendingKey, '')
  controller.dispose()
})

test('BTC unknown submission keeps its context while a later XAU submit uses a new key', async () => {
  let keyIndex = 0
  const keys = []
  const { controller, calls } = harness((method, path, body) => {
    if (method === 'POST' && path === '/quant/research/jobs') {
      const key = body.idempotencyKey
      keys.push(key)
      if (body.instId === 'BTC-USDT-SWAP') throw new Error('socket timeout')
      return {
        status: 202,
        data: submitResponse({
          jobId: 'job-xau', jobType: 'MARKET_STATE_4H', instId: 'XAU-USDT-SWAP',
          bar: '4H', idempotencyKey: key,
        }),
      }
    }
    if (method === 'GET' && path.includes('idempotencyKey=')) {
      return { status: 200, data: { jobs: [], count: 0, idempotencyKey: keys[0] } }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-xau') {
      return {
        status: 200,
        data: job({
          jobId: 'job-xau', jobType: 'MARKET_STATE_4H', instId: 'XAU-USDT-SWAP',
          bar: '4H', idempotencyKey: keys[1], parameters: { market: 'XAU-USDT-SWAP', timeframe: '4H', candleCount: 300 },
        }),
      }
    }
    return { status: 404, data: {} }
  }, {
    randomKey: () => `web-key-context-${++keyIndex}`,
  })

  await controller.submit({ instId: 'BTC-USDT-SWAP' })
  assert.equal(controller.getState().pendingSubmissions.length, 1)
  assert.equal(controller.getState().pendingSubmissions[0].instId, 'BTC-USDT-SWAP')

  await controller.submit({ instId: 'XAU-USDT-SWAP' })

  assert.equal(keys.length, 2)
  assert.notEqual(keys[0], keys[1])
  assert.equal(calls.filter(call => call.method === 'POST').length, 2)
  assert.deepEqual(controller.getState().pendingSubmissions.map(item => item.instId), ['BTC-USDT-SWAP'])
  assert.equal(controller.getState().selected.jobId, 'job-xau')
  controller.dispose()
})

test('same-context unknown submit performs only GET recovery and never reposts', async () => {
  const { controller, calls } = harness((method, path) => {
    if (method === 'POST') return { status: 504, data: { detail: '提交结果未知。' } }
    if (method === 'GET' && path.includes('idempotencyKey=')) {
      return { status: 200, data: { jobs: [], count: 0, idempotencyKey: KEY } }
    }
    return { status: 404, data: {} }
  })

  await controller.submit()
  await controller.submit()

  assert.equal(calls.filter(call => call.method === 'POST').length, 1)
  assert.equal(calls.filter(call => call.method === 'GET' && call.path.includes('idempotencyKey=')).length, 2)
  assert.equal(controller.getState().pendingSubmissions.length, 1)
  assert.match(controller.getState().error, /不会自动重发/)
  controller.dispose()
})

test('recovery rejects a wrong key or wrong context instead of selecting the first row', async () => {
  let mode = 'empty'
  const { controller } = harness((method, path) => {
    if (method === 'POST') throw new Error('socket timeout')
    if (method === 'GET' && path.includes('idempotencyKey=')) {
      if (mode === 'empty') return { status: 200, data: { jobs: [], count: 0, idempotencyKey: KEY } }
      if (mode === 'wrong-key') {
        return { status: 200, data: { jobs: [job()], count: 1, idempotencyKey: 'wrong-key-00001' } }
      }
      return {
        status: 200,
        data: {
          jobs: [job({ jobId: 'job-wrong-market', instId: 'XAU-USDT-SWAP', idempotencyKey: KEY })],
          count: 1,
          idempotencyKey: KEY,
        },
      }
    }
    return { status: 404, data: {} }
  })
  await controller.submit()
  assert.equal(controller.getState().pendingSubmissions.length, 1)

  mode = 'wrong-key'
  assert.equal(await controller.recoverByKey(KEY), false)
  assert.equal(controller.getState().selected, null)
  assert.match(controller.getState().error, /不一致/)

  mode = 'wrong-context'
  assert.equal(await controller.recoverByKey(KEY), false)
  assert.equal(controller.getState().selected, null)
  assert.equal(controller.getState().pendingSubmissions.length, 1)
  assert.match(controller.getState().error, /上下文完全一致/)
  controller.dispose()
})

test('recovery keeps the pending key when a new detail read fails for the already-selected job', async () => {
  let mode = 'pending'
  const { controller } = harness((method, path) => {
    if (method === 'POST') return { status: 504, data: { detail: '提交结果未知。' } }
    if (method === 'GET') {
      if (path.includes('idempotencyKey=')) {
        return {
          status: 200,
          data: mode === 'pending'
            ? { jobs: [], count: 0, idempotencyKey: KEY }
            : { jobs: [job()], count: 1, idempotencyKey: KEY },
        }
      }
      if (mode === 'initial-detail') return { status: 200, data: job({ status: 'RUNNING', progress: 20 }) }
      return { status: 503, data: { detail: '详情暂时不可用。' } }
    }
    return { status: 404, data: {} }
  })
  await controller.submit()
  assert.equal(controller.getState().pendingSubmissions.length, 1)

  mode = 'initial-detail'
  await controller.select('job-1')
  assert.equal(controller.getState().selected.jobId, 'job-1')

  mode = 'recover'
  assert.equal(await controller.recoverByKey(KEY), false)

  assert.equal(controller.getState().pendingSubmissions.length, 1)
  assert.match(controller.getState().error, /详情读取失败/)
  controller.dispose()
})

test('a rejected submission clears its key without lookup or replay', async () => {
  const { controller, calls } = harness((method, path) => {
    if (method === 'POST' && path === '/quant/research/jobs') {
      return { status: 400, data: { status: 400, detail: '仅支持 BTC-USDT-SWAP 4H 研究任务。' } }
    }
    return { status: 404, data: {} }
  })
  await controller.submit()
  assert.equal(calls.length, 1)
  assert.equal(controller.getState().pendingKey, '')
  assert.equal(controller.getState().error, '仅支持 BTC-USDT-SWAP 4H 研究任务。')
  controller.dispose()
})

test('re-login restore finds an unresolved submit by its persisted key', async () => {
  const storage = memoryStorage()
  const first = harness((method, path) => {
    if (method === 'POST') throw new Error('socket timeout')
    if (method === 'GET' && path.includes('idempotencyKey=')) {
      return { status: 200, data: { jobs: [], count: 0, idempotencyKey: KEY } }
    }
    return { status: 200, data: { jobs: [], count: 0, idempotencyKey: null } }
  }, { storage })
  await first.controller.submit()
  assert.equal(first.controller.getState().pendingKey, KEY)
  assert.equal(first.calls.filter(call => call.method === 'POST').length, 1)
  assert.ok(Object.values(storage.raw()).some(value => value.includes('"instId":"BTC-USDT-SWAP"')))
  first.controller.dispose()

  const second = harness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs?limit=20') {
      return { status: 200, data: { jobs: [], count: 0, idempotencyKey: null } }
    }
    if (method === 'GET' && path.includes('idempotencyKey=')) {
      return { status: 200, data: { jobs: [job({ status: 'QUEUED', progress: 0 })], count: 1, idempotencyKey: KEY } }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: job({ status: 'QUEUED', progress: 0 }) }
    }
    return { status: 404, data: {} }
  }, { storage })
  await second.controller.initialize()
  assert.equal(second.controller.getState().selected.jobId, 'job-1')
  assert.equal(second.calls.filter(call => call.method === 'POST').length, 0)
  assert.equal(second.controller.getState().pendingKey, '')
  second.controller.dispose()
})

test('page reopen in another account cannot recover or leak the previous account pending key', async () => {
  const storage = memoryStorage()
  const first = harness((method) => {
    if (method === 'POST') throw new Error('socket timeout')
    if (method === 'GET') return { status: 200, data: { jobs: [], count: 0, idempotencyKey: KEY } }
    return { status: 404, data: {} }
  }, { storage })
  await first.controller.submit()
  assert.equal(first.controller.getState().pendingSubmissions.length, 1)
  first.controller.dispose()

  const calls = []
  const second = createResearchJobsController({
    request: async (method, path) => {
      calls.push({ method, path })
      return { status: 200, data: { jobs: [], count: 0, idempotencyKey: null } }
    },
    scope: () => ({ username: 'admin', accountId: 'acct-2' }),
    storage,
  })
  await second.initialize()

  assert.equal(second.getState().pendingSubmissions.length, 0)
  assert.equal(calls.some(call => call.path.includes('idempotencyKey=')), false)
  second.dispose()
})

test('legacy pending key is never guessed as BTC and can only be recovered explicitly by exact key', async () => {
  const storage = memoryStorage()
  storage.setItem('coinscope:research-jobs:v1:admin:acct-1', JSON.stringify({ pendingKey: 'legacy-key-0001' }))
  const legacyJob = job({ idempotencyKey: 'legacy-key-0001' })
  const { controller, calls } = harness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs?limit=20') {
      return { status: 200, data: { jobs: [], count: 0, idempotencyKey: null } }
    }
    if (method === 'GET' && path.includes('idempotencyKey=legacy-key-0001')) {
      return { status: 200, data: { jobs: [legacyJob], count: 1, idempotencyKey: 'legacy-key-0001' } }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: legacyJob }
    }
    return { status: 404, data: {} }
  }, { storage })

  await controller.initialize()
  assert.equal(controller.getState().pendingSubmissions[0].legacy, true)
  assert.equal(calls.some(call => call.path.includes('idempotencyKey=')), false)

  assert.equal(await controller.recoverByKey('legacy-key-0001'), true)
  assert.equal(controller.getState().selected.jobId, 'job-1')
  assert.equal(controller.getState().pendingSubmissions.length, 0)
  controller.dispose()
})

test('a terminal task selected without a result clears loading before the deferred retry succeeds', async () => {
  let calls = 0
  const { controller } = harness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      calls += 1
      return {
        status: 200,
        data: job(calls === 1
          ? { status: 'SUCCEEDED', progress: 100, finishedAt: NOW, result: null }
          : { status: 'SUCCEEDED', progress: 100, finishedAt: NOW, result: { recovered: true } }),
      }
    }
    return { status: 404, data: {} }
  })

  assert.equal(await controller.select('job-1'), true)
  assert.equal(controller.getState().loading, false)
  await wait(() => controller.getState().selected?.result !== null, 'deferred terminal result')
  assert.equal(controller.getState().loading, false)
  assert.equal(controller.getState().selected.result.recovered, true)
  controller.dispose()
})

test('stream events and snapshots update progress, and terminal events load the stored result', async () => {
  const storage = memoryStorage()
  storage.setItem('coinscope:research-jobs:v1:admin:acct-1', JSON.stringify({ lastJobId: 'job-1' }))
  let current = job({ status: 'RUNNING', progress: 20, startedAt: NOW, attempt: 1 })
  const { controller, subscriptions, calls } = harness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs?limit=20') {
      return { status: 200, data: { jobs: [current], count: 1, idempotencyKey: null } }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: current }
    }
    return { status: 404, data: {} }
  }, { storage })

  await controller.initialize()
  assert.equal(controller.getState().selected.status, 'RUNNING')
  assert.equal(subscriptions.length, 1)
  const subscription = subscriptions[0]

  subscription.onState({ status: 'streaming', attempt: 0, lastError: null })
  assert.equal(controller.getState().subscription.status, 'streaming')

  subscription.onEvent({
    id: '1', sequence: 1, type: 'job', receivedAt: 0,
    data: { sequence: 1, jobId: 'job-1', status: 'RUNNING', progress: 45 },
  })
  assert.equal(controller.getState().selected.progress, 45)
  assert.equal(controller.getState().selected.status, 'RUNNING')

  subscription.onSnapshot({ jobId: 'job-1', status: 'RUNNING', progress: 70, result: null })
  assert.equal(controller.getState().selected.progress, 70)

  subscription.onState({ status: 'polling', attempt: 2, lastError: '事件流已关闭' })
  assert.equal(controller.getState().subscription.status, 'polling')
  assert.equal(researchSubscriptionLabel(controller.getState().subscription.status), '只读轮询')

  current = job({
    status: 'SUCCEEDED', progress: 100, startedAt: NOW, finishedAt: NOW, attempt: 1,
    result: { regime: 'trend', available: true },
  })
  subscription.onEvent({
    id: '2', sequence: 2, type: 'result', receivedAt: 0,
    data: { sequence: 2, jobId: 'job-1', status: 'SUCCEEDED', progress: 100, result: { regime: 'trend', available: true } },
  })
  await wait(() => controller.getState().selected?.status === 'SUCCEEDED'
    && controller.getState().selected?.result !== null, 'terminal detail')
  assert.deepEqual(controller.getState().selected.result, { regime: 'trend', available: true })
  assert.equal(controller.getState().selected.finishedAt, NOW)
  assert.ok(calls.filter(call => call.method === 'GET' && call.path === '/quant/research/jobs/job-1').length >= 2)
  controller.dispose()
})

test('a terminal result read failure retries and recovers without manufacturing success', async () => {
  let detailCalls = 0
  const { controller, subscriptions } = harness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      detailCalls += 1
      if (detailCalls === 1) return { status: 200, data: job({ status: 'RUNNING', progress: 60 }) }
      if (detailCalls === 2) return { status: 503, data: { detail: '终态结果暂时不可用。' } }
      return {
        status: 200,
        data: job({
          status: 'SUCCEEDED', progress: 100, finishedAt: NOW,
          result: { output: { marketState: { state: 'range' } } },
        }),
      }
    }
    return { status: 404, data: {} }
  })

  await controller.select('job-1')
  subscriptions[0].onEvent({
    id: '3', sequence: 3, type: 'job', receivedAt: 0,
    data: { sequence: 3, jobId: 'job-1', status: 'SUCCEEDED', progress: 100 },
  })
  await wait(() => controller.getState().selected?.result !== null, 'terminal retry')

  assert.equal(controller.getState().selected.status, 'SUCCEEDED')
  assert.ok(controller.getState().selected.result)
  assert.equal(detailCalls, 3)
  controller.dispose()
})

test('cancel records the initiator request and surfaces conflicts', async () => {
  let current = job({ status: 'RUNNING', progress: 40, attempt: 1, startedAt: NOW })
  let cancelStatus = 200
  const { controller, calls } = harness((method, path, body) => {
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: current }
    }
    if (method === 'POST' && path === '/quant/research/jobs/job-1/cancel') {
      if (cancelStatus === 409) {
        current = job({ status: 'FAILED', progress: 40, error: { code: 'WORKER_LOST', message: 'Worker 租约过期。', at: NOW } })
        return { status: 409, data: { detail: '任务已结束，无法取消。' } }
      }
      current = job({ status: 'CANCEL_REQUESTED', progress: 40, cancelRequested: true, startedAt: NOW })
      return {
        status: 200,
        data: { jobId: 'job-1', accepted: true, status: 'CANCEL_REQUESTED', cancelRequested: true, at: NOW },
      }
    }
    return { status: 404, data: {} }
  })
  await controller.select('job-1')
  await controller.cancel()
  const post = calls.find(call => call.method === 'POST')
  assert.equal(post.path, '/quant/research/jobs/job-1/cancel')
  assert.deepEqual(post.body, { reason: 'web-user' })
  assert.equal(controller.getState().selected.cancelRequested, true)
  assert.equal(controller.getState().selected.status, 'CANCEL_REQUESTED')

  cancelStatus = 409
  await controller.select('job-1')
  current = job({ status: 'RUNNING', progress: 40, attempt: 1, startedAt: NOW })
  await controller.cancel()
  assert.equal(controller.getState().selected.status, 'FAILED')
  assert.match(controller.getState().error, /无法取消/)
  controller.dispose()
})

test('account switch clears research state and rejects late responses from the old scope', async () => {
  let releaseOld
  const oldList = new Promise(resolve => {
    releaseOld = resolve
  })
  let firstList = true
  const { controller, scope, unsubscribed } = harness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs?limit=20') {
      if (firstList) {
        firstList = false
        return oldList
      }
      return { status: 200, data: { jobs: [job({ jobId: 'job-b', idempotencyKey: 'web-key-bbbbbbbb' })], count: 1, idempotencyKey: null } }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-a') {
      return { status: 200, data: job({ jobId: 'job-a', status: 'RUNNING', progress: 10 }) }
    }
    if (method === 'GET' && path === '/quant/research/jobs/job-b') {
      return { status: 200, data: job({ jobId: 'job-b', idempotencyKey: 'web-key-bbbbbbbb', status: 'QUEUED', progress: 0 }) }
    }
    return { status: 404, data: {} }
  })
  await controller.select('job-a')
  assert.equal(controller.getState().selected.jobId, 'job-a')

  const pending = controller.refreshList()
  scope.value = { username: 'admin', accountId: 'acct-2' }
  assert.equal(controller.syncScope(), true)
  assert.equal(controller.getState().selected, null)
  assert.deepEqual(controller.getState().jobs, [])
  assert.deepEqual(unsubscribed, ['job-a'])

  releaseOld({ status: 200, data: { jobs: [job({ jobId: 'job-a' })], count: 1, idempotencyKey: null } })
  await pending
  assert.deepEqual(controller.getState().jobs, [])

  await controller.refreshList()
  assert.equal(controller.getState().jobs[0].jobId, 'job-b')
  assert.equal(controller.getState().selected, null)
  controller.dispose()
})

test('dispose clears state and stops the active research subscription', async () => {
  const { controller, unsubscribed } = harness((method, path) => {
    if (method === 'GET' && path === '/quant/research/jobs/job-1') {
      return { status: 200, data: job({ status: 'RUNNING', progress: 10 }) }
    }
    return { status: 404, data: {} }
  })
  await controller.select('job-1')
  controller.dispose()
  assert.deepEqual(unsubscribed, ['job-1'])
  assert.equal(controller.getState().selected, null)
  assert.equal(controller.getState().subscription.status, 'stopped')
})

test('research page exposes the unified decision surface and system page keeps service status', () => {
  const researchView = readFileSync(new URL('../src/views/QuantResearchView.vue', import.meta.url), 'utf8')
  assert.match(researchView, /DecisionIndicator/)
  assert.match(researchView, /服务器自动编排/)
  assert.doesNotMatch(researchView, /ResearchJobsPanel|active==='jobs'/)

  const systemView = readFileSync(new URL('../src/views/SystemView.vue', import.meta.url), 'utf8')
  assert.match(systemView, /data-testid="research-service-status"/)
  assert.match(systemView, /\/quant\/research\/status/)
  for (const label of ['服务版本','入队开放','领取开放','队列长度','可消费队列','最旧等待时长','Worker 心跳',
    '心跳有效性','最近成功','周期调度','收盘缺口','补查范围']) {
    assert.match(systemView, new RegExp(label), label)
  }
  assert.match(systemView, /入队未核验/)
  assert.match(systemView, /领取未核验/)
  assert.match(systemView, /无 Worker/)
  assert.match(systemView, /缺口未核验/)

  const tsconfig = readFileSync(new URL('../tsconfig.json', import.meta.url), 'utf8')
  assert.match(tsconfig, /src\/utils\/researchJobs\.ts/)
  assert.match(tsconfig, /src\/utils\/researchJobsPanel\.ts/)
  assert.match(tsconfig, /src\/components\/ResearchJobsPanel\.vue/)
})
