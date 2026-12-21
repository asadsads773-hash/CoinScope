import {test} from 'node:test'
import assert from 'node:assert/strict'
import {structure4h,H4,STRUCTURE_VERSION} from '../src/utils/structure4h.js'
import {sha256} from '../src/utils/sha256.js'
const INST='BTC-USDT-SWAP'
// Same window fixed by the backend test fixture.
const SHARED_DIGEST='ff5309e8f69048f4a4876904f605cd5be3230f4e9b5fdec6a74a9b6675c04607'
const makeSeries=(from,to)=>Array.from({length:to-from+1},(_,k)=>{
  const i=from+k
  return {datetime:new Date(i*H4).toISOString(),confirmed:true,open:100,close:100,volume:10,
    high:i%6===3?110:103,low:i%6===2?90:97}
})
const series = makeSeries(0,61)
test('levels only use pre-signal confirmed pivots',()=>{
  const point = structure4h(series,61*H4)
  assert.equal(point.zones.support.center,90)
  assert.equal(point.zones.resistance.center,110)
  assert.equal(point.zones.support.count,10)
  assert.equal(point.algorithmVersion,STRUCTURE_VERSION)
  assert.equal(point.dataCutoff,61*H4)
  assert.equal(point.lastClosedAt,61*H4)
  assert.equal(point.signalOpenTime,60*H4)
  assert.equal(point.inputStartTime,0)
  assert.equal(point.inputBars,61)
  const changed=structuredClone(series)
  changed[61].close=1000
  assert.deepEqual(point,structure4h(changed,61*H4))
  changed[60].high=200
  assert.deepEqual(point.zones,structure4h(changed,61*H4).zones)
  assert.deepEqual(point.base,structure4h(changed,61*H4).base)
  const future=[...structuredClone(series),{
    ...series[0],datetime:new Date(61*H4).toISOString(),high:500,low:10,close:400,
  },{
    ...series[0],datetime:new Date(62*H4).toISOString(),high:600,low:5,close:500,
  }]
  assert.deepEqual(point,structure4h(future,61*H4))
})
test('missing, provisional, duplicate, stale and zero volume bars block the overlay',()=>{
  for (const invalid of [{confirmed:false},{provisional:true},{volume:0},{datetime:series[30].datetime},{low:400}]) {
    const rows=structuredClone(series)
    Object.assign(rows[31],invalid)
    assert.equal(structure4h(rows,61*H4),null)
  }
  assert.equal(structure4h(series,63*H4),null)
  assert.equal(structure4h(series,60*H4),null)
})

test('same window keeps one result across history length and out-of-window rows',()=>{
  const window = makeSeries(1,61)
  const point = structure4h(window,62*H4,INST)
  assert.ok(point)
  assert.equal(point.inputStartTime,H4)
  assert.equal(point.inputBars,61)
  assert.equal(point.dataCutoff,62*H4)
  assert.equal(point.lastClosedAt,62*H4)
  assert.equal(point.signalOpenTime,61*H4)
  assert.equal(point.algorithmVersion,STRUCTURE_VERSION)
  assert.equal(point.inputDigest,SHARED_DIGEST)
  const oldestZeroVolume = makeSeries(0,61)
  oldestZeroVolume[0].volume = 0
  const noisy = makeSeries(-138,61)
  noisy[0].volume = 0
  noisy[1].high = 900
  noisy[1].low = 1
  noisy.push({...noisy[0],volume:99})
  noisy.push({...noisy[0],datetime:new Date(-202*H4+3_600_000).toISOString()})
  noisy.push({...noisy[0],datetime:'not-a-timestamp'})
  const future = [...makeSeries(1,61),{...makeSeries(62,62)[0],close:110,high:120,low:80,volume:999},
    {...makeSeries(63,63)[0],close:999,high:1000,low:1,volume:1000}]
  const lengths = [window, makeSeries(0,61), oldestZeroVolume, makeSeries(-138,61), noisy, future]
  assert.equal(makeSeries(-138,61).length,200)
  for (const rows of lengths) assert.deepEqual(structure4h(rows,62*H4,INST), point)
})

test('window-internal zero volume, gap, conflict and alignment still reject',()=>{
  const point = structure4h(makeSeries(1,61),62*H4,INST)
  const zeroVolume = makeSeries(1,61)
  zeroVolume[30].volume = 0
  assert.equal(structure4h(zeroVolume,62*H4,INST), null)
  assert.equal(structure4h(makeSeries(1,61).filter((_,k)=>k!==30),62*H4,INST), null)
  assert.equal(structure4h([...makeSeries(1,61),{...makeSeries(1,61)[30],volume:20}],62*H4,INST), null)
  assert.equal(structure4h([...makeSeries(1,61),
    {...makeSeries(1,61)[0],datetime:new Date(31*H4+3_600_000).toISOString()}],62*H4,INST), null)
  assert.deepEqual(structure4h([...makeSeries(1,61),{...makeSeries(1,61)[30]}],62*H4,INST), point)
})

test('digest primitive matches the standard vector the backend hashes',()=>{
  assert.equal(sha256('abc'),'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad')
})
