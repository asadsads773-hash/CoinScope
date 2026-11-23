import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { confirmWatchlistRemoval, watchlistRemovalFeedback } from '../src/utils/watchlistRemoval.js'

const ref = value => ({ value })

function loadAction(view, action, context) {
  const source = readFileSync(new URL(`../src/views/${view}.vue`, import.meta.url), 'utf8')
  const method = source.match(new RegExp(`^(?:async )?function ${action}\\([^\\r\\n]*[\\s\\S]*?^}`, 'm'))
  assert.ok(method, `expected ${action} in ${view}`)
  return vm.runInNewContext(`${method[0]}\n${action}`, context)
}

test('the shared confirmation names the exact market, warns of irreversible data cleanup, and describes exceptions', () => {
  const previousWindow = globalThis.window
  const messages = []
  globalThis.window = { confirm: message => { messages.push(message); return messages.length === 2 } }
  try {
    assert.equal(confirmWatchlistRemoval('BTC-USDT'), false)
    assert.equal(confirmWatchlistRemoval('BTC-USDT-SWAP'), true)
    assert.match(messages[0], /BTC-USDT（现货）/)
    assert.match(messages[1], /BTC-USDT-SWAP（永续合约）/)
    for (const message of messages) {
      assert.match(message, /同步到服务器后.*没有其他账号.*永久删除.*K 线.*最新行情和资金费率快照.*历史回补断点/)
      assert.match(message, /其他账号仍收藏，则保留/)
      assert.match(message, /不会删除另一市场的行情、交易订单或策略/)
    }
  } finally {
    if (previousWindow === undefined) delete globalThis.window
    else globalThis.window = previousWindow
  }
})

test('the watchlist only confirms and removes visible exact IDs, and cancel leaves feedback unchanged', () => {
  const confirmed = [], removed = []
  const addedMessage = ref('原提示')
  const addError = ref('')
  let accepted = false
  const remove = loadAction('WatchlistView', 'removeInstrument', {
    visibleInstIds: ref(['BTC-USDT-SWAP']),
    confirmWatchlistRemoval: id => { confirmed.push(id); return accepted },
    watchlistRemovalFeedback,
    clearFeedback: () => { addedMessage.value = ''; addError.value = '' },
    addedMessage, addError,
    market: { removeInstrument: id => removed.push(id) },
  })
  remove('BTC-USDT')
  assert.deepEqual(confirmed, [])
  remove('BTC-USDT-SWAP')
  assert.deepEqual(confirmed, ['BTC-USDT-SWAP'])
  assert.deepEqual(removed, [])
  assert.equal(addedMessage.value, '原提示')
  accepted = true
  remove('BTC-USDT-SWAP')
  assert.deepEqual(removed, ['BTC-USDT-SWAP'])
  assert.equal(addedMessage.value, 'BTC-USDT-SWAP 已从当前浏览器的自选移除。')
})

test('the detail action confirms before removing the exact route ID, but does not prompt on add', async () => {
  const confirmed = [], removed = [], added = []
  const inWatchlist = ref(true)
  const watchBusy = ref(false)
  const actionFeedback = ref('')
  let accepted = false
  const toggle = loadAction('CryptoDetailView', 'toggleWatchlist', {
    disposed: false,
    instId: ref('XAU-USDT-SWAP'), inWatchlist, watchBusy, actionFeedback, actionError: ref(''),
    confirmWatchlistRemoval: id => { confirmed.push(id); return accepted },
    watchlistRemovalFeedback,
    market: { removeInstrument: id => removed.push(id), addInstrument: async id => added.push(id) },
  })
  await toggle()
  assert.deepEqual(removed, [])
  assert.equal(watchBusy.value, false)
  assert.equal(actionFeedback.value, '')
  accepted = true
  await toggle()
  assert.deepEqual(confirmed, ['XAU-USDT-SWAP', 'XAU-USDT-SWAP'])
  assert.deepEqual(removed, ['XAU-USDT-SWAP'])
  assert.equal(actionFeedback.value, 'XAU-USDT-SWAP 已从当前浏览器的自选移除。')
  inWatchlist.value = false
  await toggle()
  assert.deepEqual(confirmed, ['XAU-USDT-SWAP', 'XAU-USDT-SWAP'])
  assert.deepEqual(added, ['XAU-USDT-SWAP'])
})
