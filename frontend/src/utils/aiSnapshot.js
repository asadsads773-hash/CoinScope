const pick = (obj, keys) => Object.fromEntries(keys.split(' ').flatMap(k => {
  const v = obj?.[k]
  return typeof v === 'string' ? [[k, v.slice(0, 180)]] : typeof v === 'number' || typeof v === 'boolean' ? [[k, v]] : []
}))
const metric = (label,path,fields) => [label,id=>'/crypto/'+id+'/'+path,d=>pick(d,'instId updatedAt source '+fields)]
const rows = (list, keys, n = 6) => {
  if (!Array.isArray(list)) throw Error('响应格式不符')
  return { total: list.length, sample: list.slice(0, n).map(x => pick(x, keys)) }
}
const sessions = (x,real) => {
  const broker=x.exchange || x.broker || {}, connection=x.connection || broker.connection || {}
  const fresh=connection.connected===true && (!real || connection.environment==='REAL')
  return {...rows(x.sessions,'templateId instId bar status lastBarTime updatedAt unitVolume'), connection:pick(connection,'connected environment'),
    portfolio: fresh ? {account:pick(broker.account,'equity available balance unrealizedPnl'),
      positions:Array.isArray(broker.positions)?rows(broker.positions,'instId marginMode posSide volume averagePrice unrealizedPnl'):null,
      trades:Array.isArray(broker.trades)?rows(broker.trades,'instId direction volume price datetime'):null} : null}
}
export const sources = {
  ticker: ['交易行情', '/crypto/tickers', d => rows(d, 'instId datetime last high24h low24h changePercent24h volume24h')],
  candles: ['K 线技术面', null, d => ({...pick(d, 'instId timeframe status bias summary price priceTime barCount warning'), recent: d.candles?.slice(-4).map(v => pick(v, 'datetime time open high low close volume'))})],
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
  paper: ['现货模拟账本', '/paper-trading/state', d => ({account:pick(d.account,'currency equity available realizedPnl unrealizedPnl'),positions:rows(d.positions,'instId volume averagePrice lastPrice'),orders:rows(d.orders,'instId direction status volume price')})],
  demo: ['模拟盘量化', '/quant/live/state', d=>sessions(d,false)],
  real: ['实盘量化', '/quant/real/state', d=>sessions(d,true)],
  news: ['市场资讯', '/jin10/news', d => ({...pick(d,'updatedAt ready connected'),items:rows(d.items,'time title content important',4)})],
}
export async function snapshot(get, ids, symbol, bar, signal, headers) {
  const instId = symbol.trim().toUpperCase()
  if (!/^[A-Z0-9]{1,16}-[A-Z0-9]{1,12}(-SWAP)?$/.test(instId) || !['15m','1H','4H'].includes(bar)) throw Error('请检查品种和周期。')
  if (ids.some(id => !Object.hasOwn(sources,id))) throw Error('未知数据源。')
  const read = async id => {

    const [label, path, project] = sources[id]
    const params = id === 'ticker' ? {instIds:instId} : id === 'research' ? {instId,bar} : id === 'candles' ? {bar} : id === 'news' ? {limit:4} : {}
    try {
      const {data} = await get(typeof path === 'function' ? path(instId) : path ?? '/crypto/'+instId+'/candle-outlook',{params, signal, headers, timeout:90000})
      return [label,{data:project(data)}]
    } catch { return [label,{unavailable:true}] }
  }
  const results = []
  for (let start=0; start<ids.length; start+=4) {
    signal?.throwIfAborted()
    results.push(...await Promise.all(ids.slice(start,start+4).map(read)))
  }
  if (!results.some(([,r])=>r.data)) throw Error('未取得所选数据，未调用模型。')
  return {capturedAt:new Date().toISOString(), instId, bar, modules:Object.fromEntries(results)}
}
