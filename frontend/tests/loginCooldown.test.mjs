import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { computed, effectScope, nextTick, ref, shallowRef, watch } from 'vue'
import { loginRetryDeadline, loginWaitLabel } from '../src/utils/loginCooldown.js'

const source = name => readFileSync(new URL(`../src/${name}`, import.meta.url), 'utf8').replace(/^import .*$/gm, '')
const viewSource = source('views/LoginView.vue').match(/<script setup>([\s\S]*?)<\/script>/)[1]
const cooldownSource = source('utils/loginCooldown.js').replace(/^export /gm, '')
const start = Date.parse('2026-11-24T02:00:00Z')
const anonymous = (loginRetryAfterSeconds = 0) => ({
  user: null, configured: true, ready: true, error: '', loginRetryAfterSeconds,
  loginUnlockAt: loginRetryAfterSeconds ? new Date(start + 1000 * loginRetryAfterSeconds).toISOString() : null,
})

function fixture(state, stored = new Map(), failure = null) {
  let now = start, tick, refreshState = state, posts = 0
  const authSession = shallowRef(state)
  const context = vm.createContext({
    computed, ref, watch, authSession,
    Date: class extends Date { static now() { return now } },
    onMounted(callback) { callback() }, onBeforeUnmount() {},
    useRoute: () => ({ query: {} }),
    window: { setInterval: callback => { tick = callback; return 1 }, clearInterval() {} },
    sessionStorage: { getItem: key => stored.get(key), setItem: (key, value) => stored.set(key, value), removeItem: key => stored.delete(key) },
    refreshSession: async () => { authSession.value = refreshState },
    login: async () => { posts++; if (failure) throw failure },
    finishLogin() {},
  })
  const scope = effectScope()
  scope.run(() => vm.runInContext(`${cooldownSource}\n${viewSource}\nglobalThis.view = { remainingSeconds, unlockLabel, checkSession, submit, error }`, context))
  return { ...context.view, stop: () => scope.stop(), advance: seconds => { now += seconds * 1000; tick() },
    update: value => { refreshState = value }, posts: () => posts }
}

test('valid cooldowns use server seconds; invalid headers cannot disable login', () => {
  assert.equal(loginRetryDeadline('8', start), start + 8000)
  assert.equal(loginRetryDeadline(900, start), start + 900000)
  for (const input of [null, '', '8.5', '-1', 'garbage', NaN, Infinity, 0, 86401, true]) assert.equal(loginRetryDeadline(input, start), 0)
  assert.equal(loginWaitLabel(67), '1 分 7 秒')
})

test('refreshing a locked page restores the deadline, manual refresh cannot replay a login, and the server can clear cooldown', async () => {
  const f = fixture(anonymous(64))
  try {
    assert.equal(f.remainingSeconds.value, 64)
    assert.match(f.unlockLabel.value, /10:01:04/)
    await f.submit()
    assert.equal(f.posts(), 0)
    f.advance(10)
    assert.equal(f.remainingSeconds.value, 54)
    f.update(anonymous())
    await f.checkSession()
    await nextTick()
    assert.equal(f.remainingSeconds.value, 0)
    assert.equal(f.posts(), 0)
  } finally { f.stop() }
})

test('the last failed password response immediately begins countdown and does not auto-submit at expiry', async () => {
  const f = fixture(anonymous(), new Map(), { response: { status: 401, headers: { 'retry-after': '57' } } })
  try {
    await f.submit()
    assert.equal(f.remainingSeconds.value, 57)
    assert.match(f.error.value, /密码不正确/)
    f.advance(57)
    assert.equal(f.remainingSeconds.value, 0)
    assert.equal(f.posts(), 1)
  } finally { f.stop() }
})

test('edge-only cooldown survives reloading a tab but expires independently from backend state', async () => {
  const stored = new Map()
  const f = fixture(anonymous(), stored, { response: { status: 429, headers: { 'retry-after': '8', 'x-login-limit-scope': 'edge' } } })
  try {
    await f.submit()
    assert.equal(f.remainingSeconds.value, 8)
    const reloaded = fixture(anonymous(), stored)
    try {
      assert.equal(reloaded.remainingSeconds.value, 8)
      reloaded.advance(8)
      assert.equal(reloaded.remainingSeconds.value, 0)
      assert.equal(reloaded.posts(), 0)
    } finally { reloaded.stop() }
  } finally { f.stop() }
})
