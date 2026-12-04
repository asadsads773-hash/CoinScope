import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const release = JSON.parse(readFileSync(new URL('../src/data/quantRealPresets.json', import.meta.url), 'utf8'))

test('the real strategy catalog freezes the two presets that passed earlier fixed-parameter windows', () => {
  assert.equal(release.screened, 16)
  assert.deepEqual(release.presets.map(({ instId, bar, templateId, parameters }) => ({ instId, bar, templateId, parameters })), [
    { instId: 'BTC-USDT-SWAP', bar: '4H', templateId: 'double-ma', parameters: { fast_window: 20, slow_window: 99 } },
    { instId: 'XAU-USDT-SWAP', bar: '15m', templateId: 'dual-thrust', parameters: { k1: 0.4, k2: 0.6, fixed_size: 1 } },
  ])
})

test('the stored windows are contiguous, 600 bars each, and profitable at doubled costs', () => {
  for (const preset of release.presets) {
    const elapsedPerBar = preset.bar === '4H' ? 14_400_000 : 900_000
    assert.ok(preset.windows.length >= 3)
    for (const [index, window] of preset.windows.entries()) {
      assert.equal(Date.parse(window.end) - Date.parse(window.start), 600 * elapsedPerBar)
      if (index > 0) assert.equal(window.start, preset.windows[index - 1].end)
      assert.ok(window.stressUsdt > 0 && window.closedTrades > 0)
    }
    assert.equal(preset.continuous.bars, 600 * preset.windows.length)
    assert.equal(preset.continuous.start, preset.windows[0].start)
    assert.equal(preset.continuous.end, preset.windows.at(-1).end)
    assert.ok(preset.continuous.stressUsdt > 0)
  }
})
