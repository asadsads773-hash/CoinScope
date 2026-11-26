import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import vm from 'node:vm'

test('news follows pushed snapshots, keeps the last feed during reconnect, and closes when leaving', async () => {
  const component = await readFile(new URL('../src/components/MarketNews.vue', import.meta.url), 'utf8')
  const script = component.match(/<script setup>([\s\S]+?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const css = await readFile(new URL('../src/style.css', import.meta.url), 'utf8')
  const connections = []
  let mount
  let unmount
  class EventSource {
    static CLOSED = 2
    readyState = 0
    received
    constructor(url) {
      this.url = url
      connections.push(this)
    }
    addEventListener(name, callback) {
      assert.equal(name, 'feed')
      this.received = callback
    }
    feed(snapshot) {
      this.received({ data: JSON.stringify(snapshot) })
    }
    close() {
      this.readyState = EventSource.CLOSED
    }
  }
  const state = vm.runInNewContext(`${script}\n;({items, status, connect})`, {
    computed: get => ({ get value() { return get() } }),
    defineProps: () => ({ limit: 30 }),
    EventSource,
    onMounted: callback => { mount = callback },
    onBeforeUnmount: callback => { unmount = callback },
    ref: value => ({ value }),
  })
  mount()
  assert.equal(connections[0].url, '/api/jin10/news/stream?limit=30')
  assert.equal(connections.length, 1)
  const full = '完整段落。'.repeat(240) + '\n第二段'
  connections[0].feed({ ready: true, connected: true, items: [{ id: '1', content: full }] })
  assert.equal(state.items.value[0].content, full)
  assert.equal(state.status.value, '实时推送')

  connections[0].onerror()
  assert.match(state.status.value, /重连中/)
  assert.equal(state.items.value[0].content, full)
  connections[0].feed({ ready: true, connected: true, items: [{ id: '2', content: '新快讯' }] })
  assert.equal(state.items.value[0].id, '2')
  assert.equal(connections.length, 1)
  unmount()
  assert.equal(connections[0].readyState, EventSource.CLOSED)
  assert.doesNotMatch(component, /setInterval|60000|60_000/)
  assert.match(css.match(/\.news-text\s*\{[^}]*\}/)[0], /white-space:\s*pre-wrap/)
  assert.doesNotMatch(css.match(/\.news-text\s*\{[^}]*\}/)[0], /line-clamp|overflow:\s*hidden/)
})
