import assert from 'node:assert/strict'
import { webcrypto } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'

const accountStorageKey = 'coinscope.paper.account-id'
const uuidV4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
const savedAccount = 'ABCDEF01-2345-4ABC-9DEF-0123456789AB'
const uuidFilename = fileURLToPath(new URL('../src/utils/browserUuid.js', import.meta.url))
const accountFilename = fileURLToPath(new URL('../src/utils/paperAccount.js', import.meta.url))
const uuidSource = readFileSync(uuidFilename, 'utf8').replace(/^export /gm, '')
const accountSource = readFileSync(accountFilename, 'utf8').replace(/^import .*$/gm, '').replace(/^export /gm, '')

function loadHelpers(crypto, localStorage) {
  const context = vm.createContext({ crypto, localStorage })
  vm.runInContext(uuidSource, context, { filename: uuidFilename })
  vm.runInContext(accountSource, context, { filename: accountFilename })
  return context
}

const httpCrypto = () => ({ getRandomValues: webcrypto.getRandomValues.bind(webcrypto) })

test('HTTP crypto generates and persists an account that survives reload without being rewritten', () => {
  const values = new Map()
  let writes = 0
  const storage = {
    getItem: key => values.get(key) ?? null,
    setItem(key, value) { writes++; values.set(key, value) },
  }
  const firstVisit = loadHelpers(httpCrypto(), storage)
  const account = firstVisit.paperAccountHeaders()['X-Paper-Account']

  assert.match(account, uuidV4)
  assert.equal(values.get(accountStorageKey), account)
  assert.equal(firstVisit.paperAccountHeaders()['X-Paper-Account'], account)
  assert.equal(writes, 1)

  const reloaded = loadHelpers(undefined, storage)
  assert.equal(reloaded.paperAccountHeaders()['X-Paper-Account'], account)
  assert.equal(writes, 1)
})

test('native randomUUID is preferred when available', () => {
  let calls = 0
  const crypto = {
    randomUUID() { calls++; return savedAccount },
    getRandomValues() { throw new Error('fallback must not run') },
  }

  assert.equal(loadHelpers(crypto).createBrowserUuid(), savedAccount)
  assert.equal(calls, 1)
})

test('HTTP fallback generates distinct UUIDv4 identifiers with the standard variant', () => {
  const helpers = loadHelpers(httpCrypto())
  const identifiers = Array.from({ length: 32 }, () => helpers.createBrowserUuid())

  for (const identifier of identifiers) assert.match(identifier, uuidV4)
  assert.equal(new Set(identifiers).size, identifiers.length)
})

test('a valid stored account is preserved without crypto or writable storage', () => {
  let writes = 0
  const helpers = loadHelpers(undefined, {
    getItem: () => savedAccount,
    setItem() { writes++; throw new Error('writes blocked') },
  })

  assert.equal(helpers.paperAccountHeaders()['X-Paper-Account'], savedAccount)
  assert.equal(helpers.paperAccountHeaders()['X-Paper-Account'], savedAccount)
  assert.equal(writes, 0)
})

test('a rejected storage read returns no header and retries after storage recovers', () => {
  let blocked = true
  let writes = 0
  const helpers = loadHelpers(undefined, {
    getItem() { if (blocked) throw new Error('reads blocked'); return savedAccount },
    setItem() { writes++ },
  })

  for (let attempt = 0; attempt < 2; attempt++) {
    assert.throws(() => helpers.paperAccountHeaders(), /本地存储/)
  }
  blocked = false
  assert.equal(helpers.paperAccountHeaders()['X-Paper-Account'], savedAccount)
  assert.equal(writes, 0)
})

test('a rejected storage write never caches an unpersisted account and can recover', () => {
  let blocked = true
  let saved
  let writes = 0
  const helpers = loadHelpers(httpCrypto(), {
    getItem: () => saved ?? null,
    setItem(_key, value) {
      writes++
      if (blocked) throw new Error('writes blocked')
      saved = value
    },
  })

  for (let attempt = 0; attempt < 2; attempt++) {
    assert.throws(() => helpers.paperAccountHeaders(), /本地存储/)
  }
  assert.equal(writes, 2)
  assert.equal(saved, undefined)

  blocked = false
  const account = helpers.paperAccountHeaders()['X-Paper-Account']
  assert.match(account, uuidV4)
  assert.equal(account, saved)
  assert.equal(helpers.paperAccountHeaders()['X-Paper-Account'], saved)
  assert.equal(writes, 3)
})

test('missing secure random generation reports a browser error without blaming or writing storage', () => {
  for (const crypto of [undefined, {}]) {
    let writes = 0
    const helpers = loadHelpers(crypto, {
      getItem: () => null,
      setItem() { writes++ },
    })

    assert.throws(() => helpers.paperAccountHeaders(), error => {
      assert.match(error.message, /无法生成安全标识/)
      assert.doesNotMatch(error.message, /本地存储/)
      return true
    })
    assert.equal(writes, 0)
  }
})
