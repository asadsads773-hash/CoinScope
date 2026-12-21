import {projectFusionReport} from './fusionReport.js'
import {structure4h} from './structure4h.js'
import {structurePlans} from './structurePlans.js'

export const researchAssets = ['BTC','XAU','QQQ','SPY']

// Use only the confirmed public bars. A preview stays stable until the next close.
export async function marketPreview(get, asset, signal) {
  if (!researchAssets.includes(asset)) throw Error('请选择 BTC、XAU、QQQ 或 SPY。')
  const instId = asset+'-USDT-SWAP'
  const {data} = await get('/crypto/'+instId+'/history/page', {params:{bar:'4H',limit:100},signal,timeout:30000})
  signal?.throwIfAborted()
  if (!Array.isArray(data?.candles) || (data.instId != null && data.instId !== instId)) throw Error('公开行情品种或格式异常。')
  const facts = publicStructure(data, '4H', instId)
  return {instId,bar:'4H',modules:{'4H 量价结构':{data:facts}}}
}

function publicStructure(data, bar, instId = '') {
  if (bar !== '4H') throw Error('仅支持 4H')
  const candles = data.candles.filter(c=>c.confirmed===true&&!c.provisional)
    .sort((a,b)=>Date.parse(a.datetime)-Date.parse(b.datetime))
  const analysis = structure4h(candles, Date.now(), instId)
  if (!analysis) throw Error('缺少连续收盘数据')
  const close=Number(candles.find(c=>Date.parse(c.datetime)===analysis.end-14400000)?.close)
  const area = p => p ? { lower:p.lower, upper:p.upper, confirmedPivots:p.count } : null
  const describe = side => side===1 ? '支撑触及后收回' : side===-1 ? '阻力触及后回落' : '无确认'
  return {
    asOf:new Date(analysis.end).toISOString(), priorWilderAtr14:analysis.atr,
    support:area(analysis.zones.support), resistance:area(analysis.zones.resistance),
    priceAction:describe(analysis.zoneSide), baseline:describe(analysis.baseSide),
    close, conditionalPlans:structurePlans({...analysis,close}),
    researchOnly:true,
  }
}

const pick = (obj, keys) => Object.fromEntries(keys.split(' ').flatMap(k => {
  const v = obj?.[k]
  return typeof v === 'string' ? [[k, v.slice(0, 180)]] : typeof v === 'number' || typeof v === 'boolean' ? [[k, v]] : []
}))
const metric = (label,path,fields) => [label,id=>'/crypto/'+id+'/'+path,d=>pick(d,'instId updatedAt source '+fields)]
const rows = (list, keys, n = 6) => {
  if (!Array.isArray(list)) throw Error('响应格式不符')
  return { total: list.length, sample: list.slice(0, n).map(x => pick(x, keys)) }
}
function accountOverview(d,venue) {
  if(d?.environment!==venue || d.connection?.environment!==venue || d.connection.connected!==true ||
    !d.account || !Number.isFinite(d.at)) throw Error('账户环境或状态不一致')
  return {at:d.at,environment:venue,account:pick(d.account,'equity available unrealizedPnl frozen'),
    positions:rows(d.positions,'instId marginMode posSide volume averagePrice unrealizedPnl'),
    pending:rows(d.pending,'instId direction volume price traded status')}
}
const measurements = {
  funding: 'fundingRate settlementRate',
  flow: 'buyVolume sellVolume delta cvd',
  interest: 'contracts coinVolume usdValue',
  longShort: 'ratio',
  basis: 'spotPrice swapPrice basis basisPercent',
  orderBook: 'bidSize askSize imbalance',
  volume: 'contracts24h coinVolume24h turnover24h',
  options: 'totalContracts totalUsdValue totalInstrumentCount underlyingPrice call.markIv call.bidIv call.askIv put.markIv put.bidIv put.askIv',
  metrics: 'elr.value liquidations.totalUsd liquidations.longUsd liquidations.shortUsd',
  candles: 'price recent.0.close indicators.rsi14 indicators.ma50 indicators.ma120 indicators.macdDif indicators.macdDea indicators.macdHistogram indicators.bbUpper indicators.bbMiddle indicators.bbLower',
  ticker: 'sample.0.last sample.0.high24h sample.0.low24h sample.0.changePercent24h sample.0.volume24h',
}
function hasMeasurement(data, fields) {
  return fields.split(' ').some(path => {
    const value = path.split('.').reduce((obj, key) => obj?.[key], data)
    return Number.isFinite(value) || (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value)))
  })
}
function candleSnapshot(d, bar) {
  const result = {
    ...pick(d, 'instId timeframe status bias summary price priceTime candleCloseTime barCount warning'),
    indicators: pick(d.indicators, 'ma50 ma120 rsi14 macdDif macdDea macdHistogram bbUpper bbMiddle bbLower'),
    recent: d.candles?.slice(-4).map(v => pick(v, 'datetime time open high low close volume')),
  }
  if (bar === '4H' && d.tradePlan) {
    result.tradePlan = {
      ...pick(d.tradePlan, 'timeframe status reason referencePrice candleCloseTime validUntil support resistance preferredDirection'),
      setups: rows(d.tradePlan.setups, 'direction type status entryLow entryHigh stopLoss target1 target2 trigger invalidation').sample,
    }
  }
  return result
}
export const sources = {
  structure: ['4H 量价结构', id=>'/crypto/'+id+'/history/page', publicStructure],
  fusion: ['BTC 4H 融合实验', '/quant/fusion', d => projectFusionReport(d)],
  ticker: ['交易行情', '/crypto/tickers', d => rows(d, 'instId datetime last high24h low24h changePercent24h volume24h')],
  candles: ['K 线技术面', null, candleSnapshot],
  watchlist: ['自选', '/crypto/watchlist', d => ({total:d.instIds.length, symbols:d.instIds.filter(v=>typeof v==='string').slice(0,24)})],
  research: ['市场研究', '/quant/research', d => ({...pick(d,'instId bar updatedAt'), regime:pick(d.regime,'state adx'), signals:rows(d.signals,'id signal value dataReady')})],
  quotes: ['金十行情墙', '/jin10/quotes', d => ({fresh:d.fresh===true,quotes:rows(d.quotes,'code datetime last bid ask changePercent',12)})],
  funding: ['资金费率', id => '/crypto/'+id+'/funding-rate', d => pick(d,'instId fundingRate settlementRate fundingTime nextFundingTime datetime stale warning')],
  flow: ['主动买卖与成交差', id => '/crypto/'+id+'/order-flow', d => pick(d,'instId period unit windowStart windowEnd buyVolume sellVolume delta cvd complete scope warning')],
  interest: ['合约持仓量', id => '/crypto/'+id+'/open-interest', d => pick(d,'instId contracts coinVolume usdValue updatedAt source')],
  longShort: metric('多空人数比','long-short-ratio','ratio period'),
  basis: metric('现货与永续基差','basis','spotInstId spotPrice swapPrice basis basisPercent'),
  orderBook: metric('订单簿不平衡','order-book-imbalance','depth bidSize askSize imbalance'),
  volume: metric('成交量与成交额','volume','contracts24h coinVolume24h turnover24h quoteCcy turnoverComplete turnoverStale warning turnoverWindowStart turnoverWindowEnd'),
  options: ['期权指标', id=>'/crypto/'+id+'/options-metrics', d=>({...pick(d,'instId instFamily updatedAt totalContracts totalUsdValue totalInstrumentCount referenceExpiry referenceStrike underlyingPrice source warning'),call:pick(d.call,'instId markIv bidIv askIv'),put:pick(d.put,'instId markIv bidIv askIv')})],
  metrics: ['清算与杠杆指标', id => '/crypto/'+id+'/advanced-metrics', d => ({...pick(d,'instId updatedAt'),elr:pick(d.elr,'status value unit scope warning'),liquidations:pick(d.globalLiquidations,'status period totalUsd longUsd shortUsd complete approximated scope warning')})],
  breakout: ['BTC 突破事件', '/quant/breakout-events/btc-4h', d => ({...pick(d,'instId latest4hClose latest15mClose'),events:rows(d.events,'type direction status breakout_close_bjt breakout_close_price')})],
  monthly: ['BTC 月度复验', '/quant/btc-monthly-review', d => ({phase:d.state?.phase,...pick(d.report,'month bars to'),results:rows(d.report?.fourHour??[],'template eligible')})],
  candidates: ['候选策略模板', '/quant/templates', d => rows(d.templates,'id name bar',16)],
  demo: ['OKX 模拟盘', '/quant/live/overview', d=>accountOverview(d,'DEMO')],
  real: ['OKX 实盘', '/quant/real/overview', d=>accountOverview(d,'REAL')],
  news: ['市场资讯', '/jin10/news', d => ({...pick(d,'updatedAt ready connected'),items:rows(d.items,'time title content important',4)})],
}
export async function snapshot(get, ids, symbol, bar, signal, headers) {
  const instId = symbol.trim().toUpperCase()
  if (!/^[A-Z0-9]{1,16}-[A-Z0-9]{1,12}(-SWAP)?$/.test(instId) || !['15m','1H','4H'].includes(bar)) throw Error('请检查品种和周期。')
  if (ids.some(id => !Object.hasOwn(sources,id))) throw Error('未知数据源。')
  if (ids.includes('demo') && ids.includes('real')) throw Error('请一次只选择一个交易环境。')
  if (ids.includes('structure')) {
    if (bar !== '4H' || !researchAssets.some(s=>instId===s+'-USDT-SWAP')) throw Error('结构分析仅支持 BTC、XAU、QQQ、SPY 的 USDT 永续 4H。')
    if (ids.some(id=>!['structure','ticker','candles'].includes(id))) throw Error('结构分析只允许搭配公开行情和 K 线。')
  }
  const read = async id => {

    const [label, path, project] = sources[id]
    const params = id === 'structure' ? {bar,limit:100} : id === 'ticker' ? {instIds:instId} : id === 'research' ? {instId,bar} : id === 'candles' ? {bar} : id === 'news' ? {limit:4} : {}
    try {
      const {data} = await get(typeof path === 'function' ? path(instId) : path ?? '/crypto/'+instId+'/candle-outlook',{params, signal, headers, timeout:90000})
      const projected = project(data, bar, instId)
      if (measurements[id] && !hasMeasurement(projected, measurements[id])) {
        return [label,{unavailable:true, reason:'数据不足'}]
      }
      return [label,{data:projected}]
    } catch { return [label,{unavailable:true}] }
  }
  const results = []
  let next = 0
  async function worker() {
    while (next < ids.length) {
      signal?.throwIfAborted()
      const index = next++
      results[index] = await read(ids[index])
    }
  }
  await Promise.all(Array.from({length: Math.min(4, ids.length)}, worker))
  signal?.throwIfAborted()
  if (!results.some(([,r])=>r.data)) throw Error('未取得所选数据，未调用模型。')
  return {capturedAt:new Date().toISOString(), instId, bar, modules:Object.fromEntries(results)}
}
