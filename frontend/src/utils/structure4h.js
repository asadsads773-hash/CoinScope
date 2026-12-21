import { sha256 } from './sha256.js'

export const H4 = 14_400_000
export const STRUCTURE_VERSION = 'zones-v1'
const WARMUP = 61
const keys = ['open','high','low','close','volume']
function parse(c) {
  const bar = { time: Date.parse(c.datetime) }
  for (const key of keys) {
    bar[key] = Number(c[key])
    if (!Number.isFinite(bar[key]) || bar[key] <= 0) return null
  }
  if (bar.low > Math.min(bar.open,bar.close) || bar.high < Math.max(bar.open,bar.close)) return null
  return bar
}
const same = (left,right) => keys.every(key => left[key] === right[key])

// Same canonical text as the backend digest: Instant.toString(), then
// BigDecimal.valueOf(stripTrailingZeros).toPlainString() for every number.
function instant(ms) {
  const iso = new Date(ms).toISOString()
  return ms % 1000 === 0 ? iso.replace('.000Z','Z') : iso
}

function plain(value) {
  const text = String(value)
  if (!/e/i.test(text)) return text
  const [mantissa,exponent] = text.split(/e/i)
  const negative = mantissa.startsWith('-')
  const digits = mantissa.replace('-','').replace('.','')
  const fraction = mantissa.includes('.') ? mantissa.length - mantissa.indexOf('.') - 1 : 0
  const shift = Number(exponent) - fraction
  const cut = digits.length + shift
  const out = shift >= 0 ? digits + '0'.repeat(shift)
    : cut > 0 ? digits.slice(0,cut) + '.' + digits.slice(cut)
    : '0.' + '0'.repeat(-cut) + digits
  return (negative ? '-' : '') + out
}

function digest(instId,end,bars) {
  let canonical = `${STRUCTURE_VERSION}\n${instId}\n${instant(end)}\n`
  for (const bar of bars)
    canonical += `${bar.time}|${plain(bar.open)}|${plain(bar.high)}|${plain(bar.low)}|${plain(bar.close)}|${plain(bar.volume)}\n`
  return sha256(canonical)
}

function wilder(bars) {
  let atr = 0
  for (let i=1; i<bars.length; i++) {
    const { high, low } = bars[i]
    const prev = bars[i-1].close
    const tr = Math.max(high,prev) - Math.min(low,prev)
    atr = i<=14 ? atr+tr : (atr*13+tr)/14
    if (i===14) atr /= 14
  }
  return atr
}

// A pivot needs two later closed bars. Do not reuse the signal bar as confirmation.
function cluster(prior, side, atr, anchor) {
  const key = side === 1 ? 'low' : 'high'
  const points = []
  for (let i=2; i<prior.length-2; i++) {
    const price = prior[i][key]
    if ((anchor-price)*side < 0) continue
    if ([-2,-1,1,2].every(j => side*(prior[i+j][key]-price)>0))
      points.push({price, index:i, volume:prior[i].volume})
  }
  const meanVolume = prior.reduce((n,b)=>n+b.volume,0)/prior.length
  let best = null
  for (const p of points) {
    const group = points.filter(x => Math.abs(x.price-p.price) <= .35*atr)
    if (group.length < 2) continue
    const center = group.reduce((n,x)=>n+x.price,0)/group.length
    const score = group.reduce((n,x)=>n+Math.min(2,x.volume/meanVolume)*(1+x.index/prior.length),0)
      / (1+Math.abs(center-anchor)/atr)
    if (!best || score > best.score) best = {center, score, count:group.length}
  }
  return best
}

export function structure4h(rows, asOf = Date.now(), instId = '') {
  return structureAt(rows,asOf,H4,0,instId)
}

// The window is fixed by asOf: the 61 grid intervals that ended at or before it.
// Rows outside that window are ignored; rows inside must be valid, aligned,
// gap-free and free of conflicting duplicates.
export function structureAt(rows,asOf,interval,offset,instId='') {
  if (![asOf,interval,offset].every(Number.isFinite) || interval <= 0) return null
  const grid = Math.floor((asOf-interval-offset)/interval)*interval+offset
  const start = grid - interval*(WARMUP-1)
  const byTime = new Map()
  for (const row of rows) {
    if (!row || row.confirmed !== true || row.provisional === true) continue
    const time = Date.parse(row.datetime)
    if (!Number.isFinite(time) || time+interval > asOf || time < start) continue
    if (time > grid || (time-offset)%interval !== 0) return null
    const bar = parse(row)
    if (!bar || bar.time !== time) return null
    const previous = byTime.get(time)
    if (!previous) byTime.set(time,bar)
    else if (!same(previous,bar)) return null
  }
  if (byTime.size !== WARMUP || !byTime.has(start) || !byTime.has(grid)) return null
  const bars = []
  for (let time = start; time <= grid; time += interval) bars.push(byTime.get(time))
  if (bars.some(bar => !bar)) return null
  const signal = bars.at(-1)
  const end = grid+interval
  const prior = bars.slice(0,-1)
  const atr = wilder(prior)
  if (!(atr>0)) return null
  const recent = prior.slice(-20)
  const anchor = prior.at(-1).close
  const base = {support:{center:Math.min(...recent.map(x=>x.low))},resistance:{center:Math.max(...recent.map(x=>x.high))}}
  const zones = {support:cluster(prior,1,atr,anchor),resistance:cluster(prior,-1,atr,anchor)}
  const evaluate = pair => {
    for (const key of ['support','resistance']) {
      const point = pair[key]
      if (!point) continue
      point.lower = point.center-.175*atr
      point.upper = point.center+.175*atr
    }
    const {support:s,resistance:r} = pair
    if (s && r && s.upper>=r.lower) return 0
    const long = s && signal.low<=s.upper && signal.close>s.upper && signal.close>signal.open
    const short = r && signal.high>=r.lower && signal.close<r.lower && signal.close<signal.open
    return long ? 1 : short ? -1 : 0
  }
  return {
    end, dataCutoff:end, lastClosedAt:end, signalOpenTime:signal.time,
    inputStartTime:bars[0].time, inputBars:bars.length, algorithmVersion:STRUCTURE_VERSION,
    inputDigest:digest(instId,end,bars),
    atr, base, zones, baseSide:evaluate(base), zoneSide:evaluate(zones),
  }
}
