import assert from 'node:assert/strict'
import { webcrypto } from 'node:crypto'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'

const uuidSource = readFileSync(new URL('../src/utils/browserUuid.js', import.meta.url), 'utf8').replace(/^export /gm, '')
const accountSource = readFileSync(new URL('../src/utils/paperAccount.js', import.meta.url), 'utf8').replace(/^import .*$/gm, '').replace(/^export /gm, '')
const savedAccount = 'abcdef01-2345-4abc-9def-0123456789ab'

test('the account header uses only the authenticated server owner without reading browser storage', () => {
  let user = { accountId: savedAccount }
  const context = vm.createContext({ getCurrentUser: () => user, localStorage: { getItem() { throw new Error('must not read browser owner') } } })
  vm.runInContext(accountSource, context)
  assert.equal(context.paperAccountHeaders()['X-Paper-Account'], savedAccount)
  user = { accountId: '12345678-1234-4abc-9def-0123456789ab' }
  assert.equal(context.paperAccountHeaders()['X-Paper-Account'], user.accountId)
})

test('anonymous sessions produce no owner header', () => {
  const context = vm.createContext({ getCurrentUser: () => null })
  vm.runInContext(accountSource, context)
  assert.throws(() => context.paperAccountHeaders(), /重新登录/)
})

test('native randomUUID remains preferred for order ids', () => {
  let calls = 0
  const context = vm.createContext({ crypto: { randomUUID() { calls++; return savedAccount }, getRandomValues() { throw new Error('fallback must not run') } } })
  vm.runInContext(uuidSource, context)
  assert.equal(context.createBrowserUuid(), savedAccount)
  assert.equal(calls, 1)
})

test('HTTP fallback generates distinct secure UUIDv4 order identifiers', () => {
  const context = vm.createContext({ crypto: { getRandomValues: webcrypto.getRandomValues.bind(webcrypto) } })
  vm.runInContext(uuidSource, context)
  const ids = Array.from({ length: 32 }, () => context.createBrowserUuid())
  for (const id of ids) assert.match(id, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i)
  assert.equal(new Set(ids).size, ids.length)
})

test('missing secure random generation reports a browser error', () => {
  const context = vm.createContext({ crypto: undefined })
  vm.runInContext(uuidSource, context)
  assert.throws(() => context.createBrowserUuid(), /无法生成安全标识/)
})
