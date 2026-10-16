export function chartPriceWindow(candles, zoom, price) {
  const total = candles.length
  const startIndex = Math.floor((total - 1) * zoom.start / 100)
  const endIndex = Math.min(total, Math.ceil((total - 1) * zoom.end / 100) + 1)
  let recentLow = Infinity
  let recentHigh = -Infinity
  for (let index = startIndex; index < endIndex; index += 1) {
    recentLow = Math.min(recentLow, Number(candles[index].low))
    recentHigh = Math.max(recentHigh, Number(candles[index].high))
  }
  const centerPrice = zoom.end >= 99.99 ? price : (recentHigh + recentLow) / 2
  const span = Math.max(recentHigh - recentLow, Math.abs(centerPrice) * 0.001, Number.EPSILON)
  let min = centerPrice - span * 0.55
  let max = centerPrice + span * 0.45
  if (min > recentLow) min = recentLow - span * 0.05
  if (max < recentHigh) max = recentHigh + span * 0.05
  return { min, max }
}
