import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, nextTick, ref } from 'vue'
import { isBareInstrument, isRemovedInstrument, isValidInstrument, normalizeInstId } from '../src/utils/instruments.js'

function navigation() {
  const source = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
    .match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  const paths = []
  let focusCount = 0
  const context = vm.createContext({
    computed, nextTick, ref, isBareInstrument, isRemovedInstrument, isValidInstrument, normalizeInstId,
    useRoute: () => ({ meta: { label: '自选' } }),
    useRouter: () => ({ push: path => paths.push(path) }),
    archiveError: ref(''), onMounted() {}, onBeforeUnmount() {},
  })
  vm.runInContext(`${source}\nglobalThis.navigation = { query, searchError, searchField, mobileSearchOpen, toggleMobileSearch, dismissSearch, focusSearch, submitSearch, clearSearch }`, context)
  context.navigation.searchField.value = { focus: () => { focusCount++ } }
  return { ...context.navigation, paths, focusCount: () => focusCount }
}

test('collapsed mobile search remains reachable and focuses after it becomes visible', async () => {
  const state = navigation()
  assert.equal(state.mobileSearchOpen.value, false)
  state.toggleMobileSearch()
  await nextTick()
  assert.equal(state.mobileSearchOpen.value, true)
  assert.equal(state.focusCount(), 1)
  state.toggleMobileSearch()
  await nextTick()
  assert.equal(state.mobileSearchOpen.value, false)
  assert.equal(state.focusCount(), 1)
})

test('replacing a search icon during a click does not immediately close the mobile search', () => {
  const state = navigation()
  state.toggleMobileSearch()
  state.dismissSearch({ type: 'click', composedPath: () => [{}, { matches: () => true }] })
  assert.equal(state.mobileSearchOpen.value, true)
  state.dismissSearch({ type: 'click', composedPath: () => [{}] })
  assert.equal(state.mobileSearchOpen.value, false)
})

test('Escape dismisses a stale search error without losing the query', () => {
  const state = navigation()
  state.query.value = 'BTC'
  state.searchError.value = 'invalid'
  state.mobileSearchOpen.value = true
  state.focusSearch({ key: 'Escape' })
  assert.equal(state.mobileSearchOpen.value, false)
  assert.equal(state.searchError.value, '')
  assert.equal(state.query.value, 'BTC')
})

test('search shortcut opens the mobile field but leaves typing and modified shortcuts alone', async () => {
  const state = navigation()
  let prevented = 0
  const event = { key: '/', target: { closest: () => null }, preventDefault: () => { prevented++ } }
  state.focusSearch({ ...event, target: { closest: () => ({}) } })
  state.focusSearch({ ...event, ctrlKey: true })
  assert.equal(state.mobileSearchOpen.value, false)
  assert.equal(prevented, 0)
  state.focusSearch(event)
  await nextTick()
  assert.equal(state.mobileSearchOpen.value, true)
  assert.equal(prevented, 1)
  assert.equal(state.focusCount(), 1)
})

test('valid search closes the expanded bar while invalid input keeps its feedback visible', () => {
  const state = navigation()
  state.mobileSearchOpen.value = true
  state.query.value = 'BTC'
  state.submitSearch()
  assert.equal(state.paths[0].name, 'crypto-detail')
  assert.equal(state.paths[0].params.instId, 'BTC', 'the router should resolve shorthand against the catalog')
  assert.equal(state.mobileSearchOpen.value, false)
  assert.equal(state.query.value, '')
  state.mobileSearchOpen.value = true
  state.query.value = 'invalid input!'
  state.submitSearch()
  assert.equal(state.mobileSearchOpen.value, true)
  assert.match(state.searchError.value, /有效品种/)
  assert.equal(state.paths.length, 1)
  state.query.value = 'QQQ/USDT'
  state.submitSearch()
  assert.equal(state.paths[1].params.instId, 'QQQ-USDT', 'explicit spot must not be silently changed into a swap')
})
