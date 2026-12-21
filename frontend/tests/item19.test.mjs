import assert from 'node:assert/strict'
import test from 'node:test'
import {
  attributionItemsForRow,
  attributionKindLabel,
  isIncomeAttribution,
  normalizeIncomeAttribution,
} from '../src/utils/incomeAttribution.ts'

const digest = 'sha256:' + 'a'.repeat(64)
const AS_OF = '2026-12-18T07:00:00.000Z'
const FROM = '2026-12-11T07:00:00.000Z'
const AS_OF_MILLIS = Date.parse(AS_OF)
const BTC = 'BTC-USDT-SWAP'

function fixture() {
  return {
    currency: 'USDT',
    scope: 'INCOME_ATTRIBUTION_7D',
    environment: 'DEMO',
    from: FROM,
    asOf: AS_OF,
    asOfMillis: AS_OF_MILLIS,
    complete: true,
    billCount: 3,
    tradeBillCount: 2,
    fundingBillCount: 1,
    netRealizedPnl: 12.5,
    grossRealizedPnl: 14,
    tradingFees: -1.5,
    fundingPnl: 0,
    fillCount: 2,
    fillDuplicateIgnoredCount: 0,
    fillScanComplete: true,
    fillSetDigest: digest,
    billSetDigest: digest,
    accountId: 'acct',
    dimensions: {
      market: {
        dimension: 'MARKET',
        attributedNet: 0,
        unattributedNet: 12.5,
        totalNet: 12.5,
        difference: 0,
        reconciles: true,
        rows: [{
          key: BTC, label: BTC, kind: 'MANUAL', instId: BTC, direction: 'LONG', billCount: 3,
          grossRealizedPnl: 14, tradingFees: -1.5, fundingPnl: 0, netRealizedPnl: 12.5,
          attributed: false, sessionId: null, strategyVersionId: null, strategyName: null,
          templateId: null, bar: null, parametersDigest: null, frozenAt: null,
        }],
      },
      direction: {
        dimension: 'DIRECTION',
        attributedNet: 9,
        unattributedNet: 3.5,
        totalNet: 12.5,
        difference: 0,
        reconciles: true,
        rows: [
          {
            key: 'LONG', label: '多头 / 买入', kind: 'STRATEGY', instId: BTC, direction: 'LONG',
            billCount: 1, grossRealizedPnl: 10, tradingFees: -1, fundingPnl: 0, netRealizedPnl: 9,
            attributed: true, sessionId: 's1', strategyVersionId: 'v1', strategyName: '双均线',
            templateId: 'double-ma', bar: '4H', parametersDigest: digest, frozenAt: FROM,
          },
          {
            key: 'SHORT', label: '空头 / 卖出', kind: 'MANUAL', instId: BTC, direction: 'SHORT',
            billCount: 1, grossRealizedPnl: 4, tradingFees: -0.5, fundingPnl: 0, netRealizedPnl: 3.5,
            attributed: false, sessionId: null, strategyVersionId: null, strategyName: null,
            templateId: null, bar: null, parametersDigest: null, frozenAt: null,
          },
          {
            key: 'UNATTRIBUTED', label: '无方向或未归属', kind: 'FUNDING_UNALLOCATED', instId: BTC,
            direction: 'UNATTRIBUTED', billCount: 1, grossRealizedPnl: 0, tradingFees: 0,
            fundingPnl: 0, netRealizedPnl: 0, attributed: false, sessionId: null, strategyVersionId: null,
            strategyName: null, templateId: null, bar: null, parametersDigest: null, frozenAt: null,
          },
        ],
      },
      strategy: {
        dimension: 'STRATEGY',
        attributedNet: 9,
        unattributedNet: 3.5,
        totalNet: 12.5,
        difference: 0,
        reconciles: true,
        rows: [
          {
            key: 'v1', label: '双均线', kind: 'STRATEGY', instId: BTC, direction: 'LONG',
            billCount: 1, grossRealizedPnl: 10, tradingFees: -1, fundingPnl: 0, netRealizedPnl: 9,
            attributed: true, sessionId: 's1', strategyVersionId: 'v1', strategyName: '双均线',
            templateId: 'double-ma', bar: '4H', parametersDigest: digest, frozenAt: FROM,
          },
          {
            key: 'MANUAL', label: '人工交易', kind: 'MANUAL', instId: BTC, direction: 'SHORT',
            billCount: 1, grossRealizedPnl: 4, tradingFees: -0.5, fundingPnl: 0, netRealizedPnl: 3.5,
            attributed: false, sessionId: null, strategyVersionId: null, strategyName: null,
            templateId: null, bar: null, parametersDigest: null, frozenAt: null,
          },
          {
            key: 'FUNDING_UNALLOCATED', label: '无法拆分的资金费', kind: 'FUNDING_UNALLOCATED',
            instId: BTC, direction: 'UNATTRIBUTED', billCount: 1, grossRealizedPnl: 0, tradingFees: 0,
            fundingPnl: 0, netRealizedPnl: 0, attributed: false, sessionId: null, strategyVersionId: null,
            strategyName: null, templateId: null, bar: null, parametersDigest: null, frozenAt: null,
          },
        ],
      },
    },
    items: [
      {
        billId: '101', ts: AS_OF_MILLIS - 3000, instId: BTC, subType: '3', trade: true, funding: false,
        pnl: 10, fee: -1, net: 9, balanceChange: 9, attributionKind: 'STRATEGY',
        reason: 'ORDER_MATCHED', matchSource: 'BILL_ID', sessionId: 's1', strategyVersionId: 'v1',
        strategyName: '双均线', templateId: 'double-ma', bar: '4H', direction: 'LONG',
        orderId: 'o1', clientOrderId: 'c1', fillId: 't1', price: 100, volume: 1,
      },
      {
        billId: '102', ts: AS_OF_MILLIS - 2000, instId: BTC, subType: '5', trade: true, funding: false,
        pnl: 4, fee: -0.5, net: 3.5, balanceChange: 3.5, attributionKind: 'MANUAL',
        reason: 'ORDER_NOT_OWNED_BY_STRATEGY', matchSource: 'BILL_ID', sessionId: null,
        strategyVersionId: null, strategyName: null, templateId: null, bar: null, direction: 'SHORT',
        orderId: 'manual', clientOrderId: 'manual-c', fillId: 't2', price: 100, volume: 1,
      },
      {
        billId: '103', ts: AS_OF_MILLIS - 1000, instId: BTC, subType: '173', trade: false, funding: true,
        pnl: 0, fee: 0, net: 0, balanceChange: 0, attributionKind: 'FUNDING_UNALLOCATED',
        reason: 'FUNDING_EXTERNAL_ACTIVITY', matchSource: 'NONE', sessionId: null,
        strategyVersionId: null, strategyName: null, templateId: null, bar: null, direction: 'UNATTRIBUTED',
        orderId: null, clientOrderId: null, fillId: null, price: null, volume: null,
      },
    ],
    reasons: [
      { code: 'ORDER_MATCHED', label: '唯一匹配', kind: 'STRATEGY', billCount: 1, netRealizedPnl: 9 },
      { code: 'ORDER_NOT_OWNED_BY_STRATEGY', label: '人工交易', kind: 'MANUAL', billCount: 1, netRealizedPnl: 3.5 },
      { code: 'FUNDING_EXTERNAL_ACTIVITY', label: '同合约存在人工成交', kind: 'FUNDING_UNALLOCATED',
        billCount: 1, netRealizedPnl: 0 },
    ],
    frozenVersions: [{
      versionId: 'v1', sessionId: 's1', strategyName: '双均线', templateId: 'double-ma',
      instId: BTC, bar: '4H', parametersDigest: digest, frozenAt: FROM, snapshotSource: 'SESSION_CREATED_AT',
    }],
    message: '按市场、方向、策略三个维度分别核对。',
  }
}

test('item19 accepts a complete balanced attribution response and each dimension reconciles independently', () => {
  const value = fixture()
  assert.equal(isIncomeAttribution(value, 'DEMO', AS_OF), true)
  const normalized = normalizeIncomeAttribution(value, 'DEMO', AS_OF)
  assert.equal(normalized?.dimensions.market.totalNet, 12.5)
  assert.equal(normalized?.dimensions.direction.totalNet, 12.5)
  assert.equal(normalized?.dimensions.strategy.totalNet, 12.5)
  assert.equal(normalized?.items.length, 3)
  assert.equal(normalized?.dimensions.market.attributedNet, 0)
  assert.equal(normalized?.dimensions.market.unattributedNet, 12.5)
  assert.equal(normalized?.dimensions.strategy.attributedNet, 9)
  assert.equal(normalized?.dimensions.strategy.unattributedNet, 3.5)
})

test('item19 rejects cross-environment, unbalanced, duplicate-bill and arithmetic-tampered payloads', () => {
  const value = fixture()
  assert.equal(isIncomeAttribution(value, 'REAL', AS_OF), false)
  assert.equal(isIncomeAttribution(value, 'DEMO', '2026-12-17T07:00:00.000Z'), false)

  const unbalanced = structuredClone(value)
  unbalanced.dimensions.market.totalNet += 0.01
  assert.equal(isIncomeAttribution(unbalanced, 'DEMO', AS_OF), false)

  const duplicate = structuredClone(value)
  duplicate.items[1].billId = duplicate.items[0].billId
  assert.equal(isIncomeAttribution(duplicate, 'DEMO', AS_OF), false)

  const arithmetic = structuredClone(value)
  arithmetic.items[0].net += 0.01
  assert.equal(isIncomeAttribution(arithmetic, 'DEMO', AS_OF), false)
})

test('item19 keeps incomplete attribution hidden instead of filling missing amounts with zero', () => {
  const incomplete = {
    currency: 'USDT',
    scope: 'INCOME_ATTRIBUTION_7D',
    environment: 'DEMO',
    from: FROM,
    asOf: AS_OF,
    asOfMillis: AS_OF_MILLIS,
    complete: false,
    message: '成交历史未完整读取。',
  }
  assert.equal(isIncomeAttribution(incomplete, 'DEMO', AS_OF), true)
  assert.equal(normalizeIncomeAttribution(incomplete, 'DEMO', AS_OF), null)
})

test('item19 filters flows by market, direction and strategy without adding dimensions together', () => {
  const value = fixture()
  const marketRow = value.dimensions.market.rows[0]
  const shortRow = value.dimensions.direction.rows.find(row => row.key === 'SHORT')
  const unattributedRow = value.dimensions.direction.rows.find(row => row.key === 'UNATTRIBUTED')
  const strategyRow = value.dimensions.strategy.rows.find(row => row.key === 'v1')
  const manualRow = value.dimensions.strategy.rows.find(row => row.kind === 'MANUAL')
  const fundingRow = value.dimensions.strategy.rows.find(row => row.kind === 'FUNDING_UNALLOCATED')

  assert.deepEqual(attributionItemsForRow('market', marketRow, value.items).map(item => item.billId),
    ['101', '102', '103'])
  assert.deepEqual(attributionItemsForRow('direction', shortRow, value.items).map(item => item.billId), ['102'])
  assert.deepEqual(attributionItemsForRow('direction', unattributedRow, value.items).map(item => item.billId), ['103'])
  assert.deepEqual(attributionItemsForRow('strategy', strategyRow, value.items).map(item => item.billId), ['101'])
  assert.deepEqual(attributionItemsForRow('strategy', manualRow, value.items).map(item => item.billId), ['102'])
  assert.deepEqual(attributionItemsForRow('strategy', fundingRow, value.items).map(item => item.billId), ['103'])
  assert.equal(attributionKindLabel('MANUAL'), '人工交易')
  assert.equal(attributionKindLabel('UNMATCHED'), '未唯一匹配')
  assert.equal(attributionKindLabel('FUNDING_UNALLOCATED'), '无法拆分资金费')
})
