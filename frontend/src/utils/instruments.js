const removedCurrencies = new Set(['SOL', 'XRP'])

export const overviewInstruments = [
  { instId: 'BTC-USDT', symbol: 'BTC', name: '比特币', marketType: '现货' },
  { instId: 'QQQ-USDT-SWAP', symbol: 'QQQ', name: '纳指 ETF 合约', marketType: '永续合约' },
  { instId: 'XAUT-USDT', symbol: 'XAUT', name: '黄金代币', marketType: '现货' },
]

export function normalizeInstId(value) {
  let instId = String(value || '').trim().toUpperCase().replace(/\s+/g, '').replace(/[/_]/g, '-')
  if (/^[A-Z0-9]{2,16}$/.test(instId)) instId += '-USDT'
  return instId === 'QQQ-USDT' ? 'QQQ-USDT-SWAP' : instId
}

export function isValidInstrument(instId) {
  return /^[A-Z0-9]{2,16}-[A-Z0-9]{2,16}(-SWAP)?$/.test(instId) && !isRemovedInstrument(instId)
}

export function instrumentVariants(instId) {
  const id = normalizeInstId(instId)
  const [base, quote] = id.split('-')
  if (base === 'QQQ') return { spot: null, swap: 'QQQ-USDT-SWAP' }
  if (quote === 'USDT' && (base === 'XAUT' || base === 'XAU')) {
    return { spot: 'XAUT-USDT', swap: 'XAU-USDT-SWAP' }
  }
  return { spot: `${base}-${quote}`, swap: `${base}-${quote}-SWAP` }
}

export function instrumentName(instId) {
  const names = { BTC: '比特币', ETH: '以太坊', QQQ: '纳指 ETF 合约', XAUT: '黄金代币', XAU: '黄金永续' }
  const base = String(instId || '').split('-')[0]
  return names[base] || base
}

export function instrumentLabel(instId) {
  return String(instId || '').replace(/-SWAP$/, '').replace('-', '/')
}

export function instrumentMarketType(instId) {
  return instId?.endsWith('-SWAP') ? '永续合约' : '现货'
}

export function instrumentVolumeUnit(instId) {
  return instId?.endsWith('-SWAP') ? '张' : String(instId || '').split('-')[0]
}

export function isRemovedInstrument(instId) {
  return String(instId || '').toUpperCase().split(/[-/_]/).some(currency => removedCurrencies.has(currency))
}
