import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import { compileScript, parse } from '@vue/compiler-sfc'
import { isCredentialStatus, permissionLabel } from '../src/utils/phaseOne.js'
import {
  createCredentialAttempts,
  credentialConnectionLabel,
  credentialLastSuccessAt,
  credentialState,
  credentialStateLabel,
  isTimeoutError,
  markCredentialFailure,
  mergeCredentialSnapshot,
} from '../src/utils/okxConnections.js'

const originalWarn = console.warn
console.warn = (...args) => {
  if (String(args[0]).includes('withDirectives can only be used inside render functions.')) return
  originalWarn(...args)
}

const viewSource = readFileSync(new URL('../src/views/OkxConnectionsView.vue', import.meta.url), 'utf8')
const { descriptor } = parse(viewSource)
const { content } = compileScript(descriptor, { id: 'okx-connections-02-test', inlineTemplate: true })
const vueBindings = {}
const script = content
  .replace(/import\s*\{([^}]+)\}\s*from\s+['"]vue['"];?/g, (_, names) => {
    for (const spec of names.split(',')) {
      const [named, alias] = spec.trim().split(/\s+as\s+/)
      vueBindings[alias || named] = Vue[named]
    }
    return ''
  })
  .replace(/import\s+[\s\S]*?\s+from\s+['"][^'"]+['"];?\s*/g, '')
  .replace('export default', 'globalThis.OkxConnectionsView =')

function verified(hint, at, permissions = ['read_only'], tradePermission = false) {
  return {
    configured: true,
    checked: true,
    readable: true,
    state: 'VERIFIED',
    permissions,
    tradePermission,
    accountLevel: '2',
    positionMode: 'net_mode',
    accountHint: hint,
    checkedAt: at,
    lastSuccessAt: at,
    message: '只读连接与权限检查完成。',
  }
}

function statusFixture() {
  return {
    editable: true,
    demo: verified('****demo', 1000),
    real: verified('****real', 2000),
  }
}

function compileView() {
  return bindings => {
    const context = {
      ...vueBindings,
      createCredentialAttempts,
      credentialConnectionLabel,
      credentialLastSuccessAt,
      credentialState,
      credentialStateLabel,
      isTimeoutError,
      markCredentialFailure,
      mergeCredentialSnapshot,
      isCredentialStatus,
      permissionLabel,
      AbortController,
      ...bindings,
    }
    vm.runInNewContext(script, context)
    return context.OkxConnectionsView
  }
}

function nodeText(node) {
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(nodeText).join('')
  return node?.children == null ? '' : nodeText(node.children)
}

function collectButtons(node) {
  const found = []
  function collect(item) {
    if (item?.type === 'button') found.push(item)
    if (Array.isArray(item?.children)) item.children.forEach(collect)
  }
  collect(node)
  return found
}

function mountView(api) {
  let mounted = null
  const component = compileView()({
    api,
    onMounted: callback => { mounted = callback },
  })
  const setup = component.setup({}, { expose() {} })
  const render = () => setup({}, [])
  return {
    mount: () => mounted(),
    render,
    html: () => renderToString(render()),
    buttons: () => collectButtons(render()),
    button: text => collectButtons(render()).find(button => nodeText(button.children).includes(text)),
  }
}

function environmentHtml(html, key) {
  const start = html.indexOf(`data-environment="${key}"`)
  if (start < 0) return ''
  const next = html.indexOf('data-environment="', start + 1)
  return html.slice(start, next < 0 ? undefined : next)
}

test('credential status helpers preserve last success, isolate environments and expire attempts', () => {
  const initial = statusFixture()
  const failed = markCredentialFailure(initial, 'demo', 'FAILED', '合成认证失败', 3000)
  assert.equal(credentialState(failed.demo), 'FAILED')
  assert.equal(credentialStateLabel(failed.demo), '失败')
  assert.equal(credentialConnectionLabel(failed.demo), '失败')
  assert.equal(failed.demo.checked, false)
  assert.equal(failed.demo.readable, false)
  assert.equal(failed.demo.lastSuccessAt, 1000)
  assert.equal(credentialLastSuccessAt(failed.demo), 1000)
  assert.deepEqual(failed.demo.permissions, [])
  assert.equal(failed.demo.message, '本次核验失败，待核对。 合成认证失败')
  assert.equal(failed.real, initial.real)
  assert.equal(credentialState(failed.real), 'VERIFIED')

  const timeout = markCredentialFailure(initial, 'demo', 'TIMEOUT', '', 4000)
  assert.equal(credentialState(timeout.demo), 'UNRESOLVED')
  assert.equal(credentialStateLabel(timeout.demo), '待核对')
  assert.equal(timeout.demo.lastSuccessAt, 1000)
  assert.match(timeout.demo.message, /超时/)
  assert.equal(isTimeoutError({ code: 'ECONNABORTED' }), true)
  assert.equal(isTimeoutError({ code: 'ETIMEDOUT' }), true)
  assert.equal(isTimeoutError({ code: 'ERR_BAD_RESPONSE', response: { status: 502 } }), false)

  const attempts = createCredentialAttempts()
  const oldDemo = attempts.begin('demo')
  const newDemo = attempts.begin('demo')
  const real = attempts.begin('real')
  assert.equal(attempts.current(oldDemo), false, 'a late same-environment response must be ignored')
  assert.equal(attempts.current(newDemo), true)
  assert.equal(attempts.current(real), true, 'another environment keeps its own attempt token')

  const refreshed = verified('****new', 5000, ['read_only', 'trade'], true)
  const recovered = mergeCredentialSnapshot(failed, { ...initial, demo: refreshed }, 'demo')
  assert.equal(credentialState(recovered.demo), 'VERIFIED')
  assert.deepEqual(recovered.demo.permissions, ['read_only', 'trade'])
  assert.equal(recovered.demo.tradePermission, true)
  assert.equal(recovered.demo.lastSuccessAt, 5000)
  assert.equal(recovered.real, initial.real)
})

test('credential validator accepts explicit states and keeps rejecting malformed environments', () => {
  const data = statusFixture()
  assert.equal(isCredentialStatus(data), true)
  assert.equal(isCredentialStatus({ ...data, demo: { ...data.demo, state: 'FAILED', readable: false } }), true)
  assert.equal(isCredentialStatus({ ...data, demo: { ...data.demo, state: 'BROKEN' } }), false)
  assert.equal(isCredentialStatus({ ...data, real: { ...data.real, permissions: null } }), false)
  assert.equal(isCredentialStatus({ ...data, demo: { ...data.demo, lastSuccessAt: 'yesterday' } }), false)
})

test('component after success then failure shows failed state and last success without old normal marker', async () => {
  const initial = statusFixture()
  let verifyCalls = 0
  let putCalls = 0
  const api = {
    get: async () => ({ data: initial }),
    post: async () => {
      verifyCalls += 1
      if (verifyCalls === 1) return { data: { ...initial, demo: verified('****demo-2', 3000) } }
      const problem = new Error('Request failed with status code 502')
      problem.code = 'ERR_BAD_RESPONSE'
      problem.response = { data: { detail: '合成凭证已失效' } }
      throw problem
    },
    put: async () => {
      putCalls += 1
      return { data: initial }
    },
  }
  const page = mountView(api)
  await page.mount()
  assert.match(environmentHtml(await page.html(), 'demo'), /data-state="VERIFIED"/)
  assert.match(environmentHtml(await page.html(), 'demo'), /正常/)

  await page.button('检查连接与权限').props.onClick()
  await page.button('检查连接与权限').props.onClick()
  const html = await page.html()
  const demo = environmentHtml(html, 'demo')
  assert.match(demo, /data-state="FAILED"/)
  assert.match(demo, /本次核验/)
  assert.match(demo, /失败/)
  assert.match(demo, /合成凭证已失效/)
  assert.match(demo, /上次成功/)
  assert.doesNotMatch(demo, /只读连接[\s\S]*正常/)
  assert.match(environmentHtml(html, 'real'), /data-state="VERIFIED"/)
  assert.equal(putCalls, 0, 'clearing the failed UI state must not re-save credentials')
})

test('component timeout marks the environment pending instead of keeping readable normal', async () => {
  const initial = statusFixture()
  const api = {
    get: async () => ({ data: initial }),
    post: async () => {
      const problem = new Error('timeout of 20000ms exceeded')
      problem.code = 'ECONNABORTED'
      throw problem
    },
    put: async () => ({ data: initial }),
  }
  const page = mountView(api)
  await page.mount()
  await page.button('检查连接与权限').props.onClick()
  const html = await page.html()
  const demo = environmentHtml(html, 'demo')
  assert.match(demo, /data-state="UNRESOLVED"/)
  assert.match(demo, /待核对/)
  assert.match(demo, /上次成功/)
  assert.doesNotMatch(demo, /只读连接[\s\S]*正常/)
})

test('retry after failure restores verification and refreshes displayed permissions', async () => {
  const initial = statusFixture()
  let verifyCalls = 0
  const api = {
    get: async () => ({ data: initial }),
    post: async () => {
      verifyCalls += 1
      if (verifyCalls === 1) {
        const problem = new Error('bad gateway')
        problem.response = { data: { detail: '合成认证失败' } }
        throw problem
      }
      return { data: { ...initial, demo: verified('****new', 5000, ['read_only', 'trade'], true) } }
    },
    put: async () => ({ data: initial }),
  }
  const page = mountView(api)
  await page.mount()
  await page.button('检查连接与权限').props.onClick()
  assert.match(environmentHtml(await page.html(), 'demo'), /data-state="FAILED"/)

  await page.button('检查连接与权限').props.onClick()
  const demo = environmentHtml(await page.html(), 'demo')
  assert.match(demo, /data-state="VERIFIED"/)
  assert.match(demo, /只读、交易/)
  assert.match(demo, /\*\*\*\*new/)
  assert.doesNotMatch(demo, /data-state="FAILED"/)
})

test('a late load response cannot resurrect an old normal state while verification fails', async () => {
  const initial = statusFixture()
  let releaseLoad
  let loadCalls = 0
  const api = {
    get: async () => {
      loadCalls += 1
      if (loadCalls === 1) return { data: initial }
      return new Promise(resolve => { releaseLoad = () => resolve({ data: initial }) })
    },
    post: async () => {
      const problem = new Error('bad gateway')
      problem.response = { data: { detail: '迟到核验失败' } }
      throw problem
    },
    put: async () => ({ data: initial }),
  }
  const page = mountView(api)
  await page.mount()
  const verification = page.button('检查连接与权限').props.onClick()
  const lateLoad = page.mount()
  await verification
  releaseLoad()
  await lateLoad
  const demo = environmentHtml(await page.html(), 'demo')
  assert.match(demo, /data-state="FAILED"/)
  assert.match(demo, /迟到核验失败/)
  assert.doesNotMatch(demo, /只读连接[\s\S]*正常/)
})

test('page refresh renders a persisted failed state with last success instead of normal', async () => {
  const initial = statusFixture()
  const failed = markCredentialFailure(initial, 'demo', 'FAILED', '认证失败', 3000)
  const api = {
    get: async () => ({ data: failed }),
    post: async () => ({ data: failed }),
    put: async () => ({ data: failed }),
  }
  const page = mountView(api)
  await page.mount()
  const html = await page.html()
  const demo = environmentHtml(html, 'demo')
  assert.match(demo, /data-state="FAILED"/)
  assert.match(demo, /上次成功时间/)
  assert.match(demo, /认证失败/)
  assert.doesNotMatch(demo, /正常/)
  assert.match(environmentHtml(html, 'real'), /data-state="VERIFIED"/)
})

test('permission rejection marks only the verified environment failed and does not overwrite credentials', async () => {
  const initial = statusFixture()
  let putCalls = 0
  const api = {
    get: async () => ({ data: initial }),
    post: async () => {
      const problem = new Error('Request failed with status code 403')
      problem.response = { status: 403, data: { detail: '当前账户无权核验 OKX 凭证' } }
      throw problem
    },
    put: async () => {
      putCalls += 1
      return { data: initial }
    },
  }
  const page = mountView(api)
  await page.mount()
  await page.button('检查连接与权限').props.onClick()
  const html = await page.html()
  const demo = environmentHtml(html, 'demo')
  assert.match(demo, /data-state="FAILED"/)
  assert.match(demo, /当前账户无权核验 OKX 凭证/)
  assert.doesNotMatch(demo, /只读连接[\s\S]*正常/)
  assert.match(environmentHtml(html, 'real'), /data-state="VERIFIED"/)
  assert.equal(putCalls, 0)
})

test('page source renders no credential values and has no legacy checked-normal condition', () => {
  const template = viewSource.match(/<template>([\s\S]*?)<\/template>/)?.[1] || ''
  assert.doesNotMatch(template, /\{\{\s*form(?:\.|\[|\[.*Key)/)
  assert.doesNotMatch(template, /status\[key\]\.readable\s*\?\s*['"]正常['"]/)
  assert.match(template, /stateOf\(key\) === 'VERIFIED'/)
  assert.match(template, /上次成功/)
})
