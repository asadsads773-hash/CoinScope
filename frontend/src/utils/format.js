const moneyFormatters = new Map()

export function money(value, currency = 'USDT') {
  if (value === null || value === undefined || value === '') return '—'
  const number = Number(value)
  if (!Number.isFinite(number)) return '—'
  const magnitude = Math.abs(number)
  const digits = magnitude >= 1 ? 2 : magnitude >= 0.01 ? 4 : 8
  if (!moneyFormatters.has(digits)) {
    moneyFormatters.set(digits, new Intl.NumberFormat('en-US', {
      minimumFractionDigits: Math.min(2, digits),
      maximumFractionDigits: digits,
    }))
  }
  const formatted = moneyFormatters.get(digits).format(number)
  return `${formatted} ${currency || 'USDT'}`
}

export function signed(value, digits) {
  if (value === null || value === undefined || value === '') return '—'
  const number = Number(value)
  if (!Number.isFinite(number)) return '—'
  const decimalPlaces = digits ?? (Math.abs(number) >= 1 ? 2 : Math.abs(number) >= 0.01 ? 4 : 8)
  return `${number > 0 ? '+' : ''}${number.toFixed(decimalPlaces)}`
}

export function timeLabel(value) {
  if (!value) return '等待行情数据'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value.replace('T', ' ').slice(0, 16)
  return new Intl.DateTimeFormat('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false }).format(date)
}

export function quantity(value, unit = '', compact = true) {
  if (value === null || value === undefined || String(value).trim() === '') return '—'
  const number = Number(value)
  if (!Number.isFinite(number)) return '—'
  const label = new Intl.NumberFormat('zh-CN', {
    maximumFractionDigits: Math.abs(number) < 1 ? 6 : 2,
    notation: compact ? 'compact' : 'standard',
  }).format(number)
  return unit ? `${label} ${unit}` : label
}

export function fundingPercent(value) {
  if (value === null || value === undefined || String(value).trim() === '') return '—'
  const number = Number(value) * 100
  if (!Number.isFinite(number)) return '—'
  return `${number > 0 ? '+' : ''}${number.toFixed(4)}%`
}
