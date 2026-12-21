import assert from 'node:assert/strict'
import test from 'node:test'
import { SSEParser } from '../src/utils/sseParser.ts'
import {
  createResearchJobSubscription,
  createResearchSubscriptionHub,
} from '../src/utils/researchSubscription.ts'

const encoder = new TextEncoder()
const user = {
  accountId: 'account-a',
  username: 'operator',
  canTrade: true,
  canTradeDemo: true,
  readOnly: false,
}

const eventStream = (status = 200, contentType = 'text/event-stream') => {
  let controller
  const stream = new ReadableStream({
    start(value) {
      controller = value
    },
  })
  return {
    response: new Response(stream, {
      status,
      headers: { 'content-type': contentType },
    }),
    push(text) {
      controller.enqueue(encoder.encode(text))
    },
    close() {
      controller.close()
    },
    error(error = new Error('stream failed')) {
      controller.error(error)
    },
  }
}

const frame = (id, type, data) => (
  `id: ${id}\nevent: ${type}\ndata: ${typeof data === 'string' ? data : JSON.stringify(data)}\n\n`
)

const waitFor = async (condition, label, timeout = 1500) => {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    if (condition()) return
    await new Promise(resolve => setTimeout(resolve, 2))
  }
  throw new Error(`timed out waiting for ${label}`)
}

const immediateScheduler = () => {
  const delays = []
  const handles = new Set()
  return {
    delays,
    setTimeout(callback, delay) {
      delays.push(delay)
      let active = true
      const timer = setTimeout(() => {
        handles.delete(handle)
        if (active) callback()
      }, 0)
      const handle = {
        cancel() {
          active = false
          clearTimeout(timer)
          handles.delete(handle)
        },
      }
      handles.add(handle)
      return handle
    },
    cancelAll() {
      for (const handle of handles) handle.cancel()
    },
  }
}

test('SSE parser handles incremental chunks, CRLF, multiline data, comments and retry', () => {
  const parser = new SSEParser()
  assert.deepEqual(parser.push('\uFEFFid: 7\r'), [])
  assert.deepEqual(parser.push('\nevent: progress\r\ndata: {"jobId":"job-1",'), [])
  assert.deepEqual(parser.push('\r\ndata:"part":2}\r\nretry: 2500\r\n\r\n'), [{
    id: '7',
    event: 'progress',
    data: '{"jobId":"job-1",\n"part":2}',
    retry: 2500,
  }])
  assert.deepEqual(parser.push(': heartbeat\n\nretry: invalid\ndata: tail'), [])
  assert.deepEqual(parser.finish(), [])
  assert.deepEqual(parser.push('data: complete\n\n'), [{
    id: '7',
    event: 'message',
    data: 'complete',
    retry: null,
  }])
})

test('SSE parser consumes a trailing CR at EOF without emitting an unterminated frame', () => {
  const complete = new SSEParser()
  assert.deepEqual(complete.push('id: 8\r\nevent: job.completed\r\ndata: {"sequence":8,"status":"SUCCEEDED"}\r\n\r'), [])
  assert.deepEqual(complete.finish(), [{
    id: '8',
    event: 'job.completed',
    data: '{"sequence":8,"status":"SUCCEEDED"}',
    retry: null,
  }])
  assert.deepEqual(complete.finish(), [])
  assert.deepEqual(complete.push('id: 9\ndata: reuse-after-finish\n\n'), [{
    id: '9',
    event: 'message',
    data: 'reuse-after-finish',
    retry: null,
  }])

  const halfFrame = new SSEParser()
  assert.deepEqual(halfFrame.push('id: 9\r\ndata: {"sequence":9,"status":"SUCCEEDED"}\r'), [])
  assert.deepEqual(halfFrame.finish(), [])
})

test('SSE parser carries CRLF delimiters across chunk boundaries', () => {
  const parser = new SSEParser()
  assert.deepEqual(parser.push('id: 12\rdata: one\r'), [])
  assert.deepEqual(parser.push('\n\r'), [])
  assert.deepEqual(parser.push('\ndata: two\n\n'), [
    { id: '12', event: 'message', data: 'one', retry: null },
    { id: '12', event: 'message', data: 'two', retry: null },
  ])
})

test('CR-only complete terminal event at EOF is delivered once', async () => {
  const stream = eventStream()
  stream.push('id: 11\revent: job.completed\rdata: {"jobId":"job-cr-eof","sequence":11,"status":"SUCCEEDED"}\r\r')
  stream.close()
  const events = []
  const subscription = createResearchJobSubscription({
    jobId: 'job-cr-eof',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async () => stream.response,
    onEvent: event => events.push(event),
  })
  subscription.start()
  await subscription.done
  assert.deepEqual(events.map(event => event.sequence), [11])
  assert.equal(events[0].type, 'job.completed')
})

test('subscription streams first event before stream end, deduplicates and ignores lower sequences', async () => {
  const stream = eventStream()
  const calls = []
  const events = []
  const states = []
  const subscription = createResearchJobSubscription({
    jobId: 'job-1',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async (url, init) => {
      calls.push({ url, init })
      return stream.response
    },
    onEvent: event => events.push(event),
    onState: state => states.push(state),
    now: () => 1234,
  })
  subscription.start()
  await waitFor(() => calls.length === 1, 'stream fetch')
  assert.equal(calls[0].url, '/api/quant/research/jobs/job-1/events')
  assert.equal(calls[0].init.method, 'GET')
  assert.equal(calls[0].init.credentials, 'include')
  assert.equal(calls[0].init.cache, 'no-store')
  assert.equal(calls[0].init.redirect, 'error')
  assert.deepEqual(calls[0].init.headers, {
    Accept: 'text/event-stream',
    'X-Session-Account': 'account-a',
    'X-Session-Generation': '0',
  })
  stream.push(frame('3', 'progress', { jobId: 'job-1', sequence: 3, value: 1 }))
  await waitFor(() => events.length === 1, 'first streaming event')
  assert.equal(events[0].sequence, 3)
  assert.equal(events[0].receivedAt, 1234)
  assert.equal(states.at(-1).status, 'streaming')
  let finished = false
  subscription.done.then(() => { finished = true })
  await new Promise(resolve => setTimeout(resolve, 10))
  assert.equal(finished, false)
  stream.push(
    frame('3', 'progress', { jobId: 'job-1', sequence: 3, value: 1 })
    + frame('2', 'progress', { jobId: 'job-1', sequence: 2 })
    + frame('4', 'progress', { jobId: 'job-1', sequence: 4, value: 2 }),
  )
  await waitFor(() => events.length === 2, 'deduplicated events')
  assert.deepEqual(events.map(event => event.sequence), [3, 4])
  subscription.stop()
  await subscription.done
  assert.equal(calls[0].init.signal.aborted, true)
  assert.equal(states.at(-1).status, 'stopped')
})

test('reconnect resumes after the last sequence and sends Last-Event-ID', async () => {
  const first = eventStream()
  first.push(frame('5', 'progress', { jobId: 'job-1', sequence: 5 }))
  first.close()
  const second = eventStream()
  second.push(frame('6', 'job.completed', { jobId: 'job-1', sequence: 6, status: 'SUCCEEDED' }))
  second.close()
  const calls = []
  const events = []
  const states = []
  const scheduler = immediateScheduler()
  const subscription = createResearchJobSubscription({
    jobId: 'job-1',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async (url, init) => {
      calls.push({ url, init })
      return calls.length === 1 ? first.response : second.response
    },
    scheduler,
    backoffMillis: [10, 20],
    onEvent: event => events.push(event),
    onState: state => states.push(state),
  })
  subscription.start()
  await subscription.done
  assert.deepEqual(events.map(event => event.sequence), [5, 6])
  assert.equal(calls.length, 2)
  assert.equal(calls[1].url, '/api/quant/research/jobs/job-1/events?after=5')
  assert.equal(calls[1].init.headers['Last-Event-ID'], '5')
  assert.equal(calls[1].init.headers['X-Session-Account'], 'account-a')
  assert.equal(calls[1].init.headers['X-Session-Generation'], '0')
  assert.deepEqual(scheduler.delays.filter(delay => delay === 10 || delay === 20), [10])
  assert.ok(states.some(state => state.status === 'retrying' && state.attempt === 1))
  assert.equal(states.at(-1).status, 'stopped')
})

test('identical id-less events are delivered once', async () => {
  const stream = eventStream()
  const events = []
  let calls = 0
  const subscription = createResearchJobSubscription({
    jobId: 'job-no-id',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async () => {
      calls += 1
      return stream.response
    },
    onEvent: event => events.push(event),
  })
  subscription.start()
  await waitFor(() => calls === 1, 'subscription request start')
  stream.push(
    'event: progress\ndata: {"value":1}\n\n'
    + 'event: progress\ndata: {"value":1}\n\n',
  )
  await waitFor(() => events.length === 1, 'id-less event')
  await new Promise(resolve => setTimeout(resolve, 10))
  assert.equal(events.length, 1)
  assert.equal(events[0].sequence, null)
  subscription.stop()
  await subscription.done
})

test('stopping from an event callback suppresses every later event in the same chunk', async () => {
  const stream = eventStream()
  const events = []
  let calls = 0
  let subscription
  subscription = createResearchJobSubscription({
    jobId: 'job-stop-callback',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async () => {
      calls += 1
      return stream.response
    },
    onEvent(event) {
      events.push(event.sequence)
      subscription.stop()
    },
  })
  subscription.start()
  await waitFor(() => calls === 1, 'stop callback stream start')
  stream.push(
    'id: 1\ndata: {"sequence":1}\n\n'
    + 'id: 2\ndata: {"sequence":2}\n\n',
  )
  await subscription.done
  assert.deepEqual(events, [1])
  await waitFor(() => stream.response.body?.locked === false, 'reader lock release')
  assert.equal(stream.response.body?.locked, false)
})

test('an unterminated SSE frame at EOF is discarded rather than treated as terminal', async () => {
  const truncated = eventStream()
  truncated.push('id: 4\nevent: job.completed\ndata: {"status":"SUCCEEDED","sequence":4}')
  truncated.close()
  const terminal = eventStream()
  terminal.push(frame('5', 'job.completed', { jobId: 'job-truncated', sequence: 5, status: 'SUCCEEDED' }))
  terminal.close()
  const calls = []
  const events = []
  const states = []
  const subscription = createResearchJobSubscription({
    jobId: 'job-truncated',
    environment: 'DEMO',
    getSession: () => ({ user }),
    scheduler: immediateScheduler(),
    backoffMillis: [1],
    fetchImpl: async url => {
      calls.push(url)
      return calls.length === 1 ? truncated.response : terminal.response
    },
    onEvent: event => events.push(event),
    onState: state => states.push(state),
  })
  subscription.start()
  await subscription.done
  assert.equal(calls.length, 2)
  assert.equal(calls[1].includes('after='), false)
  assert.deepEqual(events.map(event => event.sequence), [5])
  assert.equal(states.some(state => state.status === 'retrying'), true)
  assert.equal(states.at(-1).status, 'stopped')
})

test('missing stream endpoint falls back to read-only job polling and terminal snapshot', async () => {
  const calls = []
  const events = []
  const snapshots = []
  const states = []
  const subscription = createResearchJobSubscription({
    jobId: 'job-7',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async (url, init) => {
      calls.push({ url, init })
      if (calls.length === 1) return new Response(null, { status: 404 })
      return new Response(JSON.stringify({
        jobId: 'job-7',
        status: 'SUCCEEDED',
        events: [
          { id: '8', sequence: 8, type: 'progress', data: { value: 8 } },
          { id: '8', sequence: 8, type: 'progress', data: { value: 8 } },
        ],
      }), { headers: { 'content-type': 'application/json; charset=utf-8' } })
    },
    onEvent: event => events.push(event),
    onSnapshot: snapshot => snapshots.push(snapshot),
    onState: state => states.push(state),
  })
  subscription.start()
  await subscription.done
  assert.equal(calls.length, 2)
  assert.ok(calls.every(call => call.init.method === 'GET'))
  assert.ok(calls.every(call => call.init.headers['X-Session-Account'] === 'account-a'))
  assert.equal(calls[0].url, '/api/quant/research/jobs/job-7/events')
  assert.equal(calls[1].url, '/api/quant/research/jobs/job-7')
  assert.equal(calls[1].init.headers.Accept, 'application/json')
  assert.deepEqual(events.map(event => event.sequence), [8])
  assert.equal(snapshots.length, 1)
  assert.equal(snapshots[0].status, 'SUCCEEDED')
  assert.ok(states.some(state => state.status === 'polling'))
  assert.equal(states.at(-1).status, 'stopped')
})

test('job identity mismatch in stream or poll is fatal and never delivered', async () => {
  const stream = eventStream()
  const streamed = []
  const streamErrors = []
  let streamCalls = 0
  const streamSubscription = createResearchJobSubscription({
    jobId: 'job-owner-a',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async () => {
      streamCalls += 1
      return stream.response
    },
    onEvent: event => streamed.push(event),
    onError: error => streamErrors.push(error.message),
  })
  streamSubscription.start()
  await waitFor(() => streamCalls === 1, 'cross-job stream request')
  stream.push(frame('1', 'progress', { jobId: 'job-owner-b', sequence: 1 }))
  await streamSubscription.done
  assert.equal(streamed.length, 0)
  assert.equal(streamErrors.length, 1)

  let calls = 0
  const snapshots = []
  const pollSubscription = createResearchJobSubscription({
    jobId: 'job-owner-a',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async () => {
      calls += 1
      if (calls === 1) return new Response(null, { status: 404 })
      return new Response(JSON.stringify({ jobId: 'job-owner-b', status: 'SUCCEEDED' }), {
        headers: { 'content-type': 'application/json' },
      })
    },
    onEvent() {},
    onSnapshot: snapshot => snapshots.push(snapshot),
    onError() {},
  })
  pollSubscription.start()
  await pollSubscription.done
  assert.equal(calls, 2)
  assert.equal(snapshots.length, 0)
})

test('retryable stream failures use exponential backoff before a successful reconnect', async () => {
  const terminal = eventStream()
  terminal.push(frame('9', 'job.completed', { jobId: 'job-9', sequence: 9, status: 'SUCCEEDED' }))
  terminal.close()
  const calls = []
  const states = []
  const scheduler = immediateScheduler()
  const subscription = createResearchJobSubscription({
    jobId: 'job-9',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async (url, init) => {
      calls.push({ url, init })
      if (calls.length < 3) return new Response(null, { status: 503 })
      return terminal.response
    },
    scheduler,
    backoffMillis: [10, 20, 40],
    maxStreamFailures: 4,
    onEvent() {},
    onState: state => states.push(state),
  })
  subscription.start()
  await subscription.done
  assert.equal(calls.length, 3)
  assert.deepEqual(scheduler.delays.filter(delay => [10, 20, 40].includes(delay)), [10, 20])
  assert.deepEqual(
    states.filter(state => state.status === 'retrying').map(state => state.attempt),
    [1, 2],
  )
})

test('connect and idle timeouts abort the request and enter retry state', async () => {
  const connectCalls = []
  const connectSubscription = createResearchJobSubscription({
    jobId: 'job-timeout',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: (url, init) => {
      connectCalls.push({ url, init })
      return new Promise((_, reject) => {
        init.signal.addEventListener('abort', () => reject(new Error('aborted')), { once: true })
      })
    },
    connectTimeoutMillis: 10,
    backoffMillis: [5000],
    onState() {},
  })
  connectSubscription.start()
  await waitFor(() => connectCalls.length === 1 && connectCalls[0].init.signal.aborted, 'connect timeout')
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.ok(connectSubscription.key.includes('DEMO'))
  connectSubscription.stop()
  await connectSubscription.done

  const idleStream = eventStream()
  const idleCalls = []
  let idleState = null
  const idleSubscription = createResearchJobSubscription({
    jobId: 'job-idle',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async (url, init) => {
      idleCalls.push({ url, init })
      return idleStream.response
    },
    idleTimeoutMillis: 10,
    backoffMillis: [5000],
    onState: state => {
      if (state.status === 'retrying') idleState = state
    },
  })
  idleSubscription.start()
  await waitFor(() => idleState !== null, 'idle timeout retry')
  assert.match(idleState.lastError, /超时/)
  assert.equal(idleCalls[0].init.signal.aborted, true)
  idleSubscription.stop()
  await idleSubscription.done
})

test('401 and 403 are fatal and never reconnect or fall back', async () => {
  for (const status of [401, 403]) {
    let calls = 0
    let unauthorized = 0
    let forbidden = 0
  const stateChanges = []
    let errors = 0
    const states = []
    const subscription = createResearchJobSubscription({
      jobId: `job-${status}`,
      environment: 'DEMO',
      getSession: () => ({ user }),
      fetchImpl: async () => {
        calls += 1
        return new Response(null, { status })
      },
      onUnauthorized: () => { unauthorized += 1 },
      onForbidden: () => { forbidden += 1 },
      onError: () => { errors += 1 },
      onState: state => states.push(state),
    })
    subscription.start()
    await subscription.done
    assert.equal(calls, 1)
    assert.equal(unauthorized, status === 401 ? 1 : 0)
    assert.equal(forbidden, status === 403 ? 1 : 0)
    assert.equal(errors, 1)
    assert.equal(states.at(-1).status, 'failed')
  }
})

test('late SSE 401 and 403 from a replaced session only stop the stale subscription', async () => {
  for (const status of [401, 403]) {
    let generation = 0
    let calls = 0
    let unauthorized = 0
    let forbidden = 0
    let errors = 0
    let requestGeneration = null
    const states = []
    const subscription = createResearchJobSubscription({
      jobId: `job-late-${status}`,
      environment: 'DEMO',
      accountId: 'account-a',
      getSession: () => ({ user }),
      getSessionGeneration: () => generation,
      fetchImpl: async (_url, init) => {
        calls += 1
        requestGeneration = init.headers['X-Session-Generation']
        generation += 1
        return new Response(null, { status })
      },
      onUnauthorized: () => { unauthorized += 1 },
      onForbidden: () => { forbidden += 1 },
      onError: () => { errors += 1 },
      onState: state => states.push(state),
    })
    subscription.start()
    await subscription.done
    assert.equal(calls, 1)
    assert.equal(requestGeneration, '0')
    assert.equal(unauthorized, 0)
    assert.equal(forbidden, 0)
    assert.equal(errors, 0)
    assert.equal(states.at(-1).status, 'stopped')
  }
})

test('re-login into the same account invalidates a pending SSE 401', async () => {
  let generation = 0
  let calls = 0
  let unauthorized = 0
  const states = []
  const subscription = createResearchJobSubscription({
    jobId: 'job-same-account',
    environment: 'DEMO',
    accountId: 'account-a',
    getSession: () => ({ user }),
    getSessionGeneration: () => generation,
    fetchImpl: () => {
      calls += 1
      return new Promise(resolve => queueMicrotask(() => {
        generation += 1
        resolve(new Response(null, { status: 401 }))
      }))
    },
    onUnauthorized: () => { unauthorized += 1 },
    onState: state => states.push(state),
  })
  subscription.start()
  await subscription.done
  assert.equal(calls, 1)
  assert.equal(unauthorized, 0)
  assert.equal(states.at(-1).status, 'stopped')
})

test('account or permission change stops the stream before stale events are delivered', async () => {
  let session = { user }
  const stream = eventStream()
  const events = []
  const states = []
  const subscription = createResearchJobSubscription({
    jobId: 'job-account',
    environment: 'DEMO',
    getSession: () => session,
    fetchImpl: async () => stream.response,
    onEvent: event => events.push(event),
    onState: state => states.push(state),
  })
  subscription.start()
  await waitFor(() => states.some(state => state.status === 'streaming'), 'streaming')
  stream.push(frame('1', 'progress', { jobId: 'job-account', sequence: 1 }))
  await waitFor(() => events.length === 1, 'first event')
  session = { user: { ...user, accountId: 'account-b' } }
  stream.push(frame('2', 'progress', { jobId: 'job-account', sequence: 2 }))
  await subscription.done
  assert.equal(events.length, 1)
  assert.equal(states.at(-1).status, 'stopped')

  let guestCalls = 0
  const guest = createResearchJobSubscription({
    jobId: 'job-real',
    environment: 'REAL',
    getSession: () => ({ user: { accountId: 'guest', canTradeDemo: true, canTrade: false, readOnly: true } }),
    fetchImpl: async () => {
      guestCalls += 1
      return new Response(null, { status: 200 })
    },
    onError() {},
  })
  guest.start()
  await guest.done
  assert.equal(guestCalls, 0)
})

test('scope invalidation immediately aborts a fetch that is still waiting for response headers', async () => {
  let session = { user }
  let notifyScope = () => undefined
  let calls = 0
  let aborted = false
  const states = []
  const subscription = createResearchJobSubscription({
    jobId: 'job-pending-fetch',
    environment: 'DEMO',
    getSession: () => session,
    scopeWatcher(callback) {
      notifyScope = callback
      return () => { notifyScope = () => undefined }
    },
    fetchImpl: (url, init) => {
      calls += 1
      return new Promise((_, reject) => {
        init.signal.addEventListener('abort', () => {
          aborted = true
          reject(new Error('aborted'))
        }, { once: true })
      })
    },
    onEvent() {},
    onState: state => states.push(state),
  })
  subscription.start()
  await waitFor(() => calls === 1, 'pending fetch')
  session = { user: { ...user, accountId: 'account-b' } }
  notifyScope()
  await subscription.done
  assert.equal(aborted, true)
  assert.equal(states.at(-1).status, 'stopped')
})

test('stopping during the connecting state prevents the first fetch', async () => {
  let calls = 0
  let subscription
  subscription = createResearchJobSubscription({
    jobId: 'job-stop-connecting',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: async () => {
      calls += 1
      return new Response(null, { status: 204 })
    },
    onEvent() {},
    onState(state) {
      if (state.status === 'connecting') subscription.stop()
    },
  })
  subscription.start()
  await subscription.done
  assert.equal(calls, 0)
})

test('subscription hub shares one transport, broadcasts once and cleans up after last mount', async () => {
  const created = []
  const hub = createResearchSubscriptionHub(options => {
    const entry = {
      starts: 0,
      stops: 0,
      options,
      subscription: {
        key: `${options.environment}:${options.jobId}`,
        start() {
          entry.starts += 1
        },
        stop() {
          entry.stops += 1
          options.onState?.({ status: 'stopped', attempt: 0, lastError: null })
        },
        done: Promise.resolve(),
      },
    }
    created.push(entry)
    return entry.subscription
  })
  const firstEvents = []
  const secondEvents = []
  const base = {
    jobId: 'shared-job',
    environment: 'DEMO',
    accountId: 'account-a',
  }
  const removeFirst = hub.subscribe({ ...base, onEvent: event => firstEvents.push(event) })
  const removeSecond = hub.subscribe({ ...base, onEvent: event => secondEvents.push(event) })
  assert.equal(created.length, 1)
  assert.equal(created[0].starts, 1)
  assert.equal(hub.activeCount(), 1)
  created[0].options.onEvent({ id: '1', sequence: 1, type: 'progress', data: {}, receivedAt: 1 })
  assert.equal(firstEvents.length, 1)
  assert.equal(secondEvents.length, 1)
  removeFirst()
  assert.equal(created[0].stops, 0)
  assert.equal(hub.activeCount(), 1)
  created[0].options.onEvent({ id: '2', sequence: 2, type: 'progress', data: {}, receivedAt: 2 })
  assert.equal(firstEvents.length, 1)
  assert.equal(secondEvents.length, 2)
  removeSecond()
  removeSecond()
  assert.equal(created[0].stops, 1)
  assert.equal(hub.activeCount(), 0)
  const removeThird = hub.subscribe({ ...base, onEvent() {} })
  assert.equal(created.length, 2)
  assert.equal(created[1].starts, 1)
  removeThird()
  assert.equal(created[1].stops, 1)
})

test('hub with real subscriptions creates one fetch and aborts it after the last unmount', async () => {
  let calls = 0
  let aborted = false
  const hub = createResearchSubscriptionHub()
  const base = {
    jobId: 'single-fetch',
    environment: 'DEMO',
    getSession: () => ({ user }),
    fetchImpl: (url, init) => {
      calls += 1
      return new Promise((_, reject) => {
        init.signal.addEventListener('abort', () => {
          aborted = true
          reject(new Error('aborted'))
        }, { once: true })
      })
    },
    onEvent() {},
  }
  const removeFirst = hub.subscribe(base)
  const removeSecond = hub.subscribe(base)
  await waitFor(() => calls === 1, 'single shared fetch')
  assert.equal(calls, 1)
  removeFirst()
  await new Promise(resolve => setTimeout(resolve, 5))
  assert.equal(aborted, false)
  removeSecond()
  await waitFor(() => aborted, 'last unmount abort')
  assert.equal(hub.activeCount(), 0)
  hub.closeAll()
})

test('subscription hub isolates listeners by account and environment', () => {
  const created = []
  const hub = createResearchSubscriptionHub(options => {
    const entry = {
      options,
      starts: 0,
      stops: 0,
      subscription: {
        key: `${options.environment}:${options.accountId}:${options.jobId}`,
        start() { entry.starts += 1 },
        stop() { entry.stops += 1 },
        done: Promise.resolve(),
      },
    }
    created.push(entry)
    return entry.subscription
  })
  const accountA = []
  const accountB = []
  const removeA = hub.subscribe({
    jobId: 'same-job',
    environment: 'DEMO',
    accountId: 'account-a',
    onEvent: event => accountA.push(event),
  })
  const removeB = hub.subscribe({
    jobId: 'same-job',
    environment: 'DEMO',
    accountId: 'account-b',
    onEvent: event => accountB.push(event),
  })
  assert.equal(created.length, 2)
  created[0].options.onEvent({ id: '1', sequence: 1, type: 'progress', data: { owner: 'a' }, receivedAt: 1 })
  assert.deepEqual(accountA.map(event => event.data.owner), ['a'])
  assert.deepEqual(accountB, [])
  created[1].options.onEvent({ id: '1', sequence: 1, type: 'progress', data: { owner: 'b' }, receivedAt: 1 })
  assert.deepEqual(accountA.map(event => event.data.owner), ['a'])
  assert.deepEqual(accountB.map(event => event.data.owner), ['b'])
  removeA()
  removeB()
  assert.equal(hub.activeCount(), 0)
})
