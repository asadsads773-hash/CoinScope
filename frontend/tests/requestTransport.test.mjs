import assert from 'node:assert/strict'
import test from 'node:test'
import api from '../src/utils/api.js'
import { authSession } from '../src/utils/authSession.js'
import { createAccountDeskController } from '../src/utils/accountDeskController.ts'
import {
  QuantTransportError,
  createLatestRequestCoordinator,
  createQuantRequestClient,
  createQuantScope,
  isQuantScopeCurrent,
  quantPath,
} from '../src/utils/quantRequest.ts'

const user = (accountId, overrides = {}) => ({
  accountId,
  username: accountId,
  canTrade: true,
  canTradeDemo: true,
  readOnly: false,
  ...overrides,
})

const accountSnapshot = (environment, at = 1797577200000) => ({
  environment,
  at,
  connection: { connected: true, environment },
  account: {
    valuationComplete: true,
    equity: 200,
    available: 150,
    frozen: 5,
    unrealizedPnl: 1,
  },
  positions: [],
  pending: [],
})

const deferred = () => {
  let resolve
  let reject
  const promise = new Promise((resolvePromise, rejectPromise) => {
    resolve = resolvePromise
    reject = rejectPromise
  })
  return { promise, resolve, reject }
}

const flush = () => new Promise(resolve => setImmediate(resolve))

test('quant scopes map environments explicitly and keep guests out of real accounts', () => {
  const operator = user('operator-a')
  const guest = user('guest-a', { canTrade: false, canTradeDemo: true, readOnly: true })
  assert.deepEqual(createQuantScope('DEMO', operator), {
    environment: 'DEMO',
    accountId: 'operator-a',
  })
  assert.deepEqual(createQuantScope('REAL', operator), {
    environment: 'REAL',
    accountId: 'operator-a',
  })
  assert.deepEqual(createQuantScope('DEMO', guest), {
    environment: 'DEMO',
    accountId: 'guest-a',
  })
  assert.equal(createQuantScope('REAL', guest), null)
  assert.equal(createQuantScope('DEMO', null), null)
  assert.equal(isQuantScopeCurrent({ environment: 'REAL', accountId: 'operator-a' }, guest), false)
  assert.equal(quantPath('DEMO', 'income'), '/quant/live/income')
  assert.equal(quantPath('REAL', '/trade-costs'), '/quant/real/trade-costs')
  assert.throws(() => quantPath('DEMO', '../system/okx'))
})

test('typed requests capture account headers and reject account changes after a slow response', async () => {
  let session = { user: user('account-a'), csrfToken: 'csrf-a' }
  const pending = deferred()
  const calls = []
  const transport = {
    get(path, config) {
      calls.push({ method: 'GET', path, config })
      return pending.promise
    },
    post(path, body, config) {
      calls.push({ method: 'POST', path, body, config })
      return Promise.resolve({ data: { accepted: true } })
    },
  }
  const client = createQuantRequestClient({
    scope: { environment: 'DEMO', accountId: 'account-a' },
    transport,
    getSession: () => session,
  })
  const read = client.readUnknown('/quant/live/overview')
  assert.equal(calls.length, 1)
  assert.equal(calls[0].config.withCredentials, true)
  assert.equal(calls[0].config.headers['X-Session-Account'], 'account-a')
  session = { user: user('account-b'), csrfToken: 'csrf-b' }
  pending.resolve({ data: { accountId: 'account-a' } })
  await assert.rejects(read, error => (
    error instanceof QuantTransportError && error.code === 'STALE_SCOPE'
  ))
})

test('typed requests reject a late payload even when the transport ignores abort', async () => {
  const pending = deferred()
  const controller = new AbortController()
  const client = createQuantRequestClient({
    scope: { environment: 'DEMO', accountId: 'account-a' },
    transport: {
      get() {
        return pending.promise
      },
      async post() {
        return { data: {} }
      },
    },
    getSession: () => ({ user: user('account-a') }),
  })
  const read = client.readUnknown('/quant/live/overview', { signal: controller.signal })
  controller.abort()
  pending.resolve({ data: { stale: true } })
  await assert.rejects(read, error => (
    error instanceof QuantTransportError && error.code === 'ABORTED'
  ))
})

test('typed writes run once on timeout and invalid read payloads fail closed', async () => {
  let posts = 0
  const transport = {
    async get() {
      return { data: { malformed: true } }
    },
    async post() {
      posts++
      throw Object.assign(new Error('timeout'), { code: 'ECONNABORTED' })
    },
  }
  const session = { user: user('operator-a'), csrfToken: 'csrf-a' }
  const client = createQuantRequestClient({
    scope: { environment: 'REAL', accountId: 'operator-a' },
    transport,
    getSession: () => session,
  })
  await assert.rejects(
    client.read('/quant/real/income', value => (
      value !== null && typeof value === 'object' && 'complete' in value
    )),
    error => error instanceof QuantTransportError && error.code === 'INVALID_RESPONSE',
  )
  await assert.rejects(
    client.write('/quant/real/sessions/s1/stop', {}, value => value !== null),
    error => error instanceof QuantTransportError && error.code === 'TIMEOUT',
  )
  assert.equal(posts, 1)
})

test('default typed writes reuse the shared session interceptor and CSRF token once', async () => {
  const originalAdapter = api.defaults.adapter
  const originalSession = authSession.value
  let calls = 0
  let captured
  api.defaults.adapter = async config => {
    calls++
    captured = config
    return {
      data: { accepted: true },
      status: 200,
      statusText: 'OK',
      headers: {},
      config,
      request: {},
    }
  }
  authSession.value = {
    user: user('operator-a'),
    csrfToken: 'csrf-a',
    ready: true,
  }
  try {
    const client = createQuantRequestClient({
      scope: { environment: 'REAL', accountId: 'operator-a' },
    })
    const result = await client.write(
      '/quant/real/sessions/s1/stop',
      { command: 'stop' },
      value => value !== null && typeof value === 'object' && 'accepted' in value,
    )
    assert.deepEqual(result, { accepted: true })
    assert.equal(calls, 1)
    assert.equal(captured.headers.get('X-Session-Account'), 'operator-a')
    assert.equal(captured.headers.get('X-CSRF-TOKEN'), 'csrf-a')
    assert.equal(captured.withCredentials, true)
    assert.deepEqual(JSON.parse(captured.data), { command: 'stop' })
  } finally {
    api.defaults.adapter = originalAdapter
    authSession.value = originalSession
  }
})

test('latest request coordinator cancels only the previous ticket and rejects late completion', async () => {
  const coordinator = createLatestRequestCoordinator()
  const first = coordinator.begin()
  assert.equal(coordinator.isCurrent(first), true)
  const second = coordinator.begin()
  assert.equal(first.controller.signal.aborted, true)
  assert.equal(coordinator.isCurrent(first), false)
  assert.equal(coordinator.isCurrent(second), true)
  coordinator.finish(second)
  assert.equal(coordinator.isCurrent(second), false)
  const third = coordinator.begin()
  coordinator.cancel()
  assert.equal(third.controller.signal.aborted, true)
  assert.equal(coordinator.isCurrent(third), false)
})

function accountControllerFixture(initialSession) {
  let session = initialSession
  const calls = []
  const timers = []
  const states = []
  const responder = { handler: null }
  const transport = {
    get(path, config) {
      calls.push({ path, config })
      if (responder.handler) return responder.handler(path, config)
      return Promise.resolve({ data: accountSnapshot(path.includes('/real/') ? 'REAL' : 'DEMO') })
    },
    async post() {
      throw Error('unexpected write')
    },
  }
  const controller = createAccountDeskController({
    getSession: () => session,
    transport,
    createClient: scope => createQuantRequestClient({
      scope,
      transport,
      getSession: () => session,
    }),
    scheduleTimer(callback, delayMillis) {
      const timer = { callback, delayMillis, cancelled: false }
      timers.push(timer)
      return { cancel() { timer.cancelled = true } }
    },
    pollMillis: 30000,
    expiryMillis: 65000,
    requestTimeoutMillis: 30000,
    onChange(state) {
      states.push({ ...state })
    },
  })
  return {
    controller,
    calls,
    timers,
    states,
    responder,
    setSession(value) { session = value },
  }
}

test('account desk rejects slow old-account responses and clears old scope on switch', async () => {
  const fixture = accountControllerFixture({
    user: user('account-a'),
    csrfToken: 'csrf-a',
  })
  const first = deferred()
  fixture.responder.handler = () => first.promise
  const staleLoad = fixture.controller.load('DEMO')
  const staleRequest = fixture.calls[0]
  assert.equal(staleRequest.path, '/quant/live/overview')
  assert.equal(staleRequest.config.headers['X-Session-Account'], 'account-a')

  const second = deferred()
  fixture.setSession({ user: user('account-b'), csrfToken: 'csrf-b' })
  fixture.responder.handler = () => second.promise
  const currentLoad = fixture.controller.load('DEMO')
  assert.equal(staleRequest.config.signal.aborted, true)
  assert.equal(fixture.controller.getState().snapshot, null)
  assert.equal(fixture.calls[1].config.headers['X-Session-Account'], 'account-b')

  second.resolve({ data: accountSnapshot('DEMO', 3) })
  await currentLoad
  assert.equal(fixture.controller.getState().snapshot.at, 3)

  first.resolve({ data: accountSnapshot('DEMO', 1) })
  await staleLoad
  await flush()
  assert.equal(fixture.controller.getState().snapshot.at, 3)
  assert.ok(fixture.timers.some(timer => timer.delayMillis === 30000 && !timer.cancelled))
  assert.ok(fixture.timers.some(timer => timer.delayMillis === 65000 && !timer.cancelled))
})

test('account desk never requests real for a guest and disposes timers and pending requests', async () => {
  const fixture = accountControllerFixture({
    user: user('guest-a', { canTrade: false, canTradeDemo: true, readOnly: true }),
    csrfToken: 'guest-csrf',
  })
  await fixture.controller.load('REAL')
  assert.equal(fixture.calls.length, 0)
  assert.match(fixture.controller.getState().failure, /无权/)

  await fixture.controller.load('DEMO')
  assert.equal(fixture.calls.length, 1)
  assert.equal(fixture.calls[0].path, '/quant/live/overview')
  assert.equal(fixture.calls[0].config.headers['X-Session-Account'], 'guest-a')

  const pending = deferred()
  fixture.responder.handler = () => pending.promise
  const load = fixture.controller.load('DEMO')
  const activeRequest = fixture.calls.at(-1)
  fixture.controller.dispose()
  assert.equal(activeRequest.config.signal.aborted, true)
  assert.equal(fixture.controller.getState().snapshot, null)
  assert.ok(fixture.timers.every(timer => timer.cancelled))
  pending.resolve({ data: accountSnapshot('DEMO') })
  await load
  assert.equal(fixture.controller.getState().snapshot, null)
})

test('account desk switches environment atomically, refreshes by polling and expires stale data', async () => {
  const fixture = accountControllerFixture({
    user: user('operator-a'),
    csrfToken: 'csrf-a',
  })
  const demo = deferred()
  const real = deferred()
  const pending = new Map([
    ['/quant/live/overview', demo],
    ['/quant/real/overview', real],
  ])
  fixture.responder.handler = path => pending.get(path).promise
  const demoLoad = fixture.controller.load('DEMO')
  const realLoad = fixture.controller.load('REAL')
  assert.equal(fixture.calls[0].config.signal.aborted, true)
  assert.equal(fixture.controller.getState().snapshot, null)
  real.resolve({ data: accountSnapshot('REAL', 10) })
  await realLoad
  demo.resolve({ data: accountSnapshot('DEMO', 9) })
  await demoLoad
  await flush()
  assert.equal(fixture.controller.getState().snapshot.environment, 'REAL')
  assert.equal(fixture.controller.getState().snapshot.at, 10)

  const expiry = fixture.timers.find(timer => timer.delayMillis === 65000 && !timer.cancelled)
  assert.ok(expiry)
  expiry.callback()
  assert.equal(fixture.controller.getState().snapshot, null)
  assert.match(fixture.controller.getState().failure, /已过期/)

  const poll = fixture.timers.find(timer => timer.delayMillis === 30000 && !timer.cancelled)
  assert.ok(poll)
  fixture.responder.handler = () => Promise.resolve({ data: accountSnapshot('REAL', 11) })
  const before = fixture.calls.length
  poll.callback()
  await flush()
  assert.equal(fixture.calls.length, before + 1)
  assert.equal(fixture.controller.getState().snapshot.at, 11)
  fixture.controller.dispose()
})

test('account desk clears disconnected data and keeps one recovery poll scheduled', async () => {
  const fixture = accountControllerFixture({
    user: user('operator-a'),
    csrfToken: 'csrf-a',
  })
  fixture.responder.handler = () => Promise.reject(new Error('offline'))
  await fixture.controller.load('DEMO')
  assert.equal(fixture.controller.getState().snapshot, null)
  assert.match(fixture.controller.getState().failure, /账户快照不可用/)
  assert.equal(fixture.calls.length, 1)
  assert.equal(fixture.timers.filter(timer => timer.delayMillis === 30000 && !timer.cancelled).length, 1)
  fixture.controller.dispose()
  assert.ok(fixture.timers.filter(timer => timer.delayMillis === 30000).every(timer => timer.cancelled))
})
