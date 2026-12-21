import assert from 'node:assert/strict'
import http from 'node:http'
import {once} from 'node:events'
import {resolve} from 'node:path'
import {mkdir,writeFile} from 'node:fs/promises'
import {fileURLToPath} from 'node:url'
import {chromium} from 'playwright'
import {createProductionServer} from '../server.mjs'

const AS_OF_MILLIS=Date.parse('2026-12-18T07:00:00.000Z')
const AS_OF=new Date(AS_OF_MILLIS).toISOString()
const FROM=new Date(AS_OF_MILLIS-7*24*60*60*1000).toISOString()
const CALENDAR_DATES=Array.from({length:8},(_,index)=>`2026-12-${String(11+index).padStart(2,'0')}`)
const digest=character=>`sha256:${character.repeat(64)}`

const EXPECTED={
  DEMO:{
    income:{
      netRealizedPnl:12.3456,
      grossRealizedPnl:13.3456,
      tradingFees:-1,
      fundingPnl:0,
      transferIn:1000,
      transferOut:-300,
      netExternalFlow:700,
      reportedBalanceChange:712.3456,
      tradeBillCount:2,
      fundingBillCount:1,
      transferInCount:1,
      transferOutCount:1,
      uniqueBillCount:5,
      duplicateIgnoredCount:1,
      billCount:3,
      transferBillCount:2,
      totalBillCount:5,
      market:'BTC-USDT-SWAP',
      digest:digest('a'),
    },
    tradeCost:{
      billSetDigest:digest('b'),
      fillSetDigest:digest('c'),
      estimatedBillId:'demo-est-202',
      unavailableBillId:'demo-unavail-101',
      unavailableReason:'PASSIVE_ORDER_PLACEMENT_ONLY',
      feeSigned:-0.1,
      realizedPnl:0.5,
      netAfterFee:0.4,
      balanceChange:0.4,
      halfSpreadBps:50,
      halfSpreadUsdt:0.5,
      slippageBps:50,
      slippageUsdt:0.5,
      totalDeviationBps:100,
      totalDeviationUsdt:1,
      unavailableFeeSigned:-0.05,
      unavailableRealizedPnl:-1,
      unavailableNetAfterFee:-1.05,
    },
  },
  REAL:{
    income:{
      netRealizedPnl:-3.4567,
      grossRealizedPnl:-2.4567,
      tradingFees:-1,
      fundingPnl:0,
      transferIn:2400,
      transferOut:-600,
      netExternalFlow:1800,
      reportedBalanceChange:1796.5433,
      tradeBillCount:3,
      fundingBillCount:2,
      transferInCount:1,
      transferOutCount:1,
      uniqueBillCount:7,
      duplicateIgnoredCount:2,
      billCount:5,
      transferBillCount:2,
      totalBillCount:7,
      market:'ETH-USDT-SWAP',
      digest:digest('d'),
    },
    tradeCost:{
      billSetDigest:digest('e'),
      fillSetDigest:digest('f'),
      estimatedBillId:'real-est-202',
      unavailableBillId:'real-unavail-101',
      unavailableReason:'QUOTE_NOT_RECORDED',
      feeSigned:-0.25,
      realizedPnl:1.25,
      netAfterFee:1,
      balanceChange:1,
      halfSpreadBps:50,
      halfSpreadUsdt:6,
      slippageBps:25,
      slippageUsdt:3,
      totalDeviationBps:75,
      totalDeviationUsdt:9,
      unavailableFeeSigned:0.15,
      unavailableRealizedPnl:-2.5,
      unavailableNetAfterFee:-2.35,
    },
  },
}

const signedText=value=>`${value>0?'+':''}${value.toLocaleString('en-US',{maximumFractionDigits:8})}`

const EQUITY_EXPECTED={
  DEMO:{firstEquity:282.5,lastEquity:812.5,marginUsed:250,netExternalFlow:500,adjusted:30,equityChange:530},
  REAL:{firstEquity:182.25,lastEquity:412.25,marginUsed:90,netExternalFlow:300,adjusted:-70,equityChange:230},
}

const CAPITAL_EXPECTED={
  DEMO:{average:100,ratio:0.123456,percent:12.3456},
  REAL:{average:200,ratio:-0.0172835,percent:-1.72835},
}

function forwardValidationFixture(){
  const day=86_400_000
  const start=new Date(AS_OF_MILLIS-90*day).toISOString()
  const observationId='obs-forward-browser-1'
  const version='33333333-3333-4333-8333-333333333333'
  const trades=Array.from({length:20},(_,index)=>[
    {
      fillId:`open-${index}`,billId:String(9000+index*2),orderId:`open-order-${index}`,
      clientOrderId:`open-client-${index}`,instId:'BTC-USDT-SWAP',side:'BUY',posSide:'LONG',
      ts:new Date(Date.parse(start)+100000+index*2000).toISOString(),executionKind:'OPEN',
      roundTripId:`trip-${index}`,size:1,pnl:0,fee:-0.15,net:-0.15,
    },{
      fillId:`close-${index}`,billId:String(9001+index*2),orderId:`close-order-${index}`,
      clientOrderId:`close-client-${index}`,instId:'BTC-USDT-SWAP',side:'SELL',posSide:'LONG',
      ts:new Date(Date.parse(start)+101000+index*2000).toISOString(),executionKind:'CLOSE',
      roundTripId:`trip-${index}`,size:1,pnl:3,fee:-0.4,net:2.6,
    },
  ]).flat()
  const trips=Array.from({length:20},(_,index)=>({
    roundTripId:`trip-${index}`,instId:'BTC-USDT-SWAP',direction:'LONG',
    openedAt:new Date(Date.parse(start)+100000+index*2000).toISOString(),
    closedAt:new Date(Date.parse(start)+101000+index*2000).toISOString(),
    openQuantity:1,closedQuantity:1,openFillCount:1,closeFillCount:1,
    grossPnl:3,fees:-0.55,funding:0,net:2.45,status:'CLOSED',
    fillIds:[`open-${index}`,`close-${index}`],
    billIds:[String(9000+index*2),String(9001+index*2)],
  }))
  const samples=Array.from({length:91},(_,index)=>{
    const sampledAt=new Date(Date.parse(start)+index*day).toISOString()
    return {
      sampledAt,samplingKey:`seed-${index}`,sessionStatus:'RUNNING',ledgerStatus:'COMPLETE',
      ledgerCoveredFrom:start,ledgerCoveredTo:sampledAt,versionId:version,eventCount:0,
      fillCount:40,billCount:40,fillScanComplete:true,evidenceDigest:'d'.repeat(64),
    }
  })
  const sealedResult={
    acceptanceId:'acceptance-forward-browser-1',resultId:'acceptance-forward-browser-1',
    observationId,cutoffAt:AS_OF,windowEndAt:AS_OF,requiredEndAt:AS_OF,
    modelVersion:'V12-FORWARD-MODEL-2',criteriaDigest:'c'.repeat(64),
    sourceDigest:'d'.repeat(64),baselineDigest:'e'.repeat(64),eventDigest:'f'.repeat(64),
    orderDigest:'1'.repeat(64),fillDigest:'2'.repeat(64),billDigest:'3'.repeat(64),
    conclusion:'PASSED',passed:true,netProfitUsdt:49,feeUsdt:11,fundingFeeUsdt:0,
    closedRoundTripCount:20,reconciliationVerdict:'RECONCILED',
    sealedAt:AS_OF,sealedBy:'forward-worker',evidence:{status:'sealed'},
  }
  const report={
    enabled:true,environment:'DEMO',scope:'FORWARD_OBSERVATION',asOf:AS_OF,
    observationId,accountId:'okx-demo-99887766',startAt:start,
    frozenAt:new Date(Date.parse(start)-60000).toISOString(),frozenBy:'browser-operator',
    requiredEndAt:AS_OF,cutoffAt:AS_OF,status:'PASSED',runHealth:'HEALTHY',passed:true,
    historicalPassed:true,requiresNewObservation:false,currentPassBlockedByStale:false,
    durationSatisfied:true,sampleSatisfied:true,windowReadyToSeal:true,
    validObservationSeconds:90*86400,requiredObservationSeconds:90*86400,
    validObservationDays:90,requiredObservationDays:90,interruptionCount:0,restartCount:0,
    faultCount:0,sessionEventCount:0,lastSampledAt:AS_OF,identityStatus:'VERIFIED',
    evidenceModelVersion:'V12-FORWARD-EVIDENCE-2',
    strategy:{
      sessionId:'session-forward-1',versionId:version,lifecycleVersionId:version,
      templateId:'double-ma',strategyName:'双均线前向',instId:'BTC-USDT-SWAP',bar:'4H',
      parametersDigest:'b'.repeat(64),strategyDigest:'b'.repeat(64),
      contentDigest:'c'.repeat(64),lifecycleBoundAtMs:Date.parse(start)-60000,
      identityStatus:'VERIFIED',
    },
    criteria:{
      minDurationDays:90,minClosedTrades:20,minNetProfitUsdt:49,maxTradingCostUsdt:0,
      maxRealizedDrawdownUsdt:8,maxEvidenceGapSeconds:86400,criteriaDigest:'c'.repeat(64),
    },
    metrics:{
      matchedBillCount:40,matchedFillCount:40,openingBillCount:20,closingFillCount:20,
      closedTradeCount:20,roundTripCount:20,grossRealizedPnl:60,tradingFees:-11,fundingPnl:0,
      tradingCostsUsdt:11,netAfterCostUsdt:49,realizedDrawdownUsdt:8,settlementCcy:'USDT',
    },
    excluded:{
      preStart:0,preStartPosition:0,preStartPendingOrder:0,preStartPositionClose:0,
      preStartPositionPnl:0,lateRecord:0,manual:1,otherVersion:1,otherInstance:0,
      otherInstrument:0,real:0,otherAccount:0,
      transfer:0,duplicateIgnored:1,ambiguousMatch:0,unattributedSettlement:0,unclassified:0,
      fundingUnattributed:0,fundingExcludedUsdt:0,unverifiedOrder:0,unverifiedFill:0,
      missingFill:0,missingBill:0,reverseFill:0,multiCurrency:0,
    },
    currentHealth:{
      status:'HEALTHY',asOf:AS_OF,lastSampledAt:AS_OF,fresh:true,gapCount:0,faultCount:0,
      interruptionCount:0,restartCount:0,
    },
    currentEvaluation:{
      status:'PASSED',passed:true,blocked:false,reason:'CURRENT_AND_SEALED_EVIDENCE_HEALTHY',
    },
    sealedResult,
    baseline:{
      status:'SEALED',frozenAt:start,preStartPositionCount:0,preStartPendingOrderCount:0,
      preStartOrderCount:0,positionDigest:'4'.repeat(64),orderDigest:'5'.repeat(64),
      pendingOrderDigest:'6'.repeat(64),ledgerDigest:'7'.repeat(64),sourceDigest:'8'.repeat(64),
    },
    integrityFailures:[],passFailures:[],warnings:[],gaps:[],samples,matchedTrades:trades,
    roundTrips:trips,complete:true,
    sampling:{enabled:false,sampleDelaySeconds:300,nextDueAt:null,lastAttemptAt:AS_OF},
    message:'历史窗口已封存通过，当前证据健康。',
  }
  return {
    report,
    overview:{
      enabled:true,environment:'DEMO',scope:'FORWARD_PROFIT_VALIDATION',asOf:AS_OF,
      readEnabled:true,freezeEnabled:false,samplingEnabled:false,sealedLookupEnabled:true,
      accountAvailable:true,message:'当前健康度与历史封存结果分开展示。',
      observations:[report],
      eligibleSessions:[{
        sessionId:'session-forward-1',lifecycleVersionId:version,versionId:version,
        accountId:'okx-demo-99887766',environment:'DEMO',templateId:'double-ma',
        strategyName:'双均线前向',instId:'BTC-USDT-SWAP',bar:'4H',status:'RUNNING',
        strategyDigest:'b'.repeat(64),contentDigest:'c'.repeat(64),bindingStatus:'BOUND',
        lifecycleState:'OBSERVING',
        createdAt:new Date(Date.parse(start)-3600000).toISOString(),existingOrderCount:0,
        canFreezeNewObservation:true,
      }],
    },
  }
}

function capitalEfficiencyFixture(environment){
  const expected=CAPITAL_EXPECTED[environment]
  const income=EXPECTED[environment].income
  const windowMs=AS_OF_MILLIS-Date.parse(FROM)
  const coverageSeconds=windowMs/1000
  const capitalTimeSeconds=expected.average*coverageSeconds
  const report={
    enabled:true,
    scope:'ACCOUNT_CAPITAL_EFFICIENCY',
    environment,
    currency:'USDT',
    accountId:environment==='REAL'?'okx-real-55667788':'okx-demo-99887766',
    from:FROM,
    to:AS_OF,
    requestedFrom:FROM,
    requestedTo:AS_OF,
    generatedAt:new Date(AS_OF_MILLIS+2000).toISOString(),
    windowSeconds:coverageSeconds,
    bucketSeconds:300,
    maxGapSeconds:600,
    coverageComplete:true,
    scopeAligned:true,
    complete:true,
    efficiencyAvailable:true,
    zeroDenominator:false,
    zeroMarginCovered:false,
    definition:'资金占用定义为账户级 USDT 线性永续已占用初始保证金（OKX 余额明细 imr）；不含权益、可用资金、名义敞口或浮动盈亏。',
    intervalRule:'相邻有效保证金快照按采样时刻左闭右开持有；缺失、重复冲突或长断档记为缺口。',
    formula:'averageOccupiedCapital = SUM(marginUsed * effectiveDurationSeconds) / SUM(effectiveDurationSeconds)',
    efficiencyFormula:'intervalEfficiency = netRealizedPnl / averageOccupiedCapital; no annualization',
    coverage:{
      complete:true,
      coverageMilliseconds:windowMs,
      coverageSeconds,
      coverageRatio:1,
      expiredMilliseconds:0,
      gapCount:0,
      gaps:[],
      coveredSegments:[{from:FROM,to:AS_OF,durationMilliseconds:windowMs}],
      expiredSegments:[],
    },
    samples:{
      inputCount:2018,
      uniqueCount:2017,
      validMarginCount:2017,
      duplicateIgnoredCount:1,
      conflictingDuplicateCount:0,
      validIntervalCount:2016,
      zeroMarginIntervalCount:0,
      outsideAnchorUsed:false,
    },
    denominator:{
      available:true,
      capitalTimeUsdtSeconds:capitalTimeSeconds,
      capitalTimeUsdtHours:capitalTimeSeconds/3600,
      averageOccupiedUsdt:expected.average,
      zeroMarginCovered:false,
    },
    numerator:{
      from:FROM,
      to:AS_OF,
      environment,
      accountId:environment==='REAL'?'okx-real-55667788':'okx-demo-99887766',
      currency:'USDT',
      complete:true,
      reasonCode:'OK',
      billCount:income.billCount,
      tradeBillCount:income.tradeBillCount,
      fundingBillCount:income.fundingBillCount,
      transferBillCount:income.transferBillCount,
      unclassifiedBillCount:0,
      netRealizedPnl:income.netRealizedPnl,
      grossRealizedPnl:income.grossRealizedPnl,
      tradingFees:income.tradingFees,
      fundingPnl:income.fundingPnl,
      transferIn:income.transferIn,
      transferOut:income.transferOut,
      netExternalFlow:income.netExternalFlow,
      billSetDigest:income.digest,
      watermark:{
        syncStatus:'COMPLETE',
        syncPhase:'DONE',
        committed:true,
        reused:false,
        queryCovered:true,
        windowFrom:FROM,
        windowTo:AS_OF,
        coveredFrom:FROM,
        coveredTo:AS_OF,
        runId:'browser-fixture-run',
        reasonCode:'OK',
      },
    },
    efficiency:{
      available:true,
      zeroDenominator:false,
      annualization:'NONE',
      ratio:expected.ratio,
      percent:expected.percent,
    },
    reasonCodes:[],
    message:'已在同一时间窗、同一环境与账户下，用已核对净收益除以时间加权平均占用保证金；结果为区间效率，未做年化。',
  }
  if(errorMode==='incomplete'){
    report.numerator={
      ...report.numerator,
      complete:false,
      reasonCode:'INCOME_SYNC_INCOMPLETE',
      netRealizedPnl:null,
      grossRealizedPnl:null,
      tradingFees:null,
      fundingPnl:null,
      transferIn:null,
      transferOut:null,
      netExternalFlow:null,
      billSetDigest:null,
    }
    report.complete=false
    report.scopeAligned=false
    report.efficiencyAvailable=false
    report.efficiency={...report.efficiency,available:false,ratio:null,percent:null}
    report.reasonCodes=['INCOME_SYNC_INCOMPLETE']
    report.message='同期净收益流水未完整核对，区间效率不计算。'
  }
  if(errorMode==='arithmetic')report.efficiency.percent+=0.01
  return report
}

function equityHistoryFixture(environment){
  const expected=EQUITY_EXPECTED[environment]
  const bucketMs=Date.now()
  const bucket=index=>bucketMs-600000+index*300000
  const stamp=index=>new Date(bucket(index)).toISOString()
  const recorded=index=>{
    const first=index===0
    return {
      bucketStart:stamp(index),
      bucketStartMs:bucket(index),
      recorded:true,
      sampledAt:new Date(bucket(index)+12000).toISOString(),
      sampledAtMs:bucket(index)+12000,
      equity:first?expected.firstEquity:expected.lastEquity,
      marginUsed:first?expected.marginUsed:expected.marginUsed,
      marginSource:'OKX_BALANCE_USDT_IMR',
      valuationComplete:true,
      marginComplete:true,
      flowComplete:true,
      flowFrom:first?null:stamp(0),
      netExternalFlow:first?0:expected.netExternalFlow,
      externalFlowIn:first?0:expected.netExternalFlow,
      externalFlowOut:0,
      flowBillCount:first?0:1,
      flowDigest:first?null:digest('e').replace('sha256:',''),
      equityChangeSincePrevious:first?null:expected.equityChange,
      transferAdjustedChangeSincePrevious:first?null:expected.adjusted,
      comparisonFrom:first?null:stamp(0),
      complete:true,
      reasonCode:'OK',
    }
  }
  const missing={
    bucketStart:stamp(1),
    bucketStartMs:bucket(1),
    recorded:false,
    sampledAt:null,
    sampledAtMs:null,
    equity:null,
    marginUsed:null,
    marginSource:null,
    valuationComplete:false,
    marginComplete:false,
    flowComplete:false,
    flowFrom:null,
    netExternalFlow:null,
    externalFlowIn:null,
    externalFlowOut:null,
    flowBillCount:null,
    flowDigest:null,
    equityChangeSincePrevious:null,
    transferAdjustedChangeSincePrevious:null,
    comparisonFrom:null,
    complete:false,
    reasonCode:'NO_SAMPLE',
  }
  const points=[recorded(0),missing,recorded(2)]
  return {
    enabled:true,
    environment,
    scope:'ACCOUNT_EQUITY_HISTORY',
    currency:'USDT',
    accountId:environment==='REAL'?'okx-real-55667788':'okx-demo-99887766',
    from:new Date(bucketMs-7*24*60*60*1000).toISOString(),
    to:new Date(bucketMs).toISOString(),
    generatedAt:new Date(bucketMs+20000).toISOString(),
    bucketSeconds:300,
    complete:false,
    coverageComplete:false,
    pointCount:points.length,
    recordedBucketCount:2,
    missingBucketCount:1,
    incompleteRecordCount:0,
    gapCount:1,
    message:'权益曲线按采样桶记录，缺失时间桶断线显示。',
    points,
    gaps:[{from:stamp(1),to:new Date(bucket(1)+300000).toISOString(),bucketCount:1,reason:'NO_SAMPLE'}],
  }
}

function incomeFixture(environment){
  const expected=EXPECTED[environment].income
  return {
    from:FROM,
    asOf:AS_OF,
    asOfMillis:AS_OF_MILLIS,
    currency:'USDT',
    scope:'ACCOUNT_LINEAR_SWAP_7D',
    environment,
    complete:true,
    billCount:expected.billCount,
    incomeBillCount:expected.billCount,
    transferBillCount:expected.transferBillCount,
    totalBillCount:expected.totalBillCount,
    duplicateIgnoredCount:expected.duplicateIgnoredCount,
    unclassifiedBillCount:0,
    grossRealizedPnl:expected.grossRealizedPnl,
    tradingFees:expected.tradingFees,
    fundingPnl:expected.fundingPnl,
    netRealizedPnl:expected.netRealizedPnl,
    transfers:{
      currency:'USDT',
      transferIn:expected.transferIn,
      transferOut:expected.transferOut,
      netExternalFlow:expected.netExternalFlow,
      billCount:expected.transferBillCount,
      transferInCount:expected.transferInCount,
      transferOutCount:expected.transferOutCount,
    },
    reconciliation:{
      complete:true,
      formula:'grossRealizedPnl + tradingFees + fundingPnl = netRealizedPnl',
      balanceFormula:'reportedBalanceChange = netRealizedPnl + netExternalFlow + unexplainedBalanceChange',
      incomeScanComplete:true,
      transferScanComplete:true,
      balanceComplete:true,
      balanceReconciled:true,
      tradeBillCount:expected.tradeBillCount,
      fundingBillCount:expected.fundingBillCount,
      transferInCount:expected.transferInCount,
      transferOutCount:expected.transferOutCount,
      unclassifiedBillCount:0,
      uniqueBillCount:expected.uniqueBillCount,
      duplicateIgnoredCount:expected.duplicateIgnoredCount,
      rowBalanceDifferenceCount:0,
      computedNetRealizedPnl:expected.netRealizedPnl,
      reportedNetRealizedPnl:expected.netRealizedPnl,
      difference:0,
      netExternalFlow:expected.netExternalFlow,
      reportedBalanceChange:expected.reportedBalanceChange,
      unexplainedBalanceChange:0,
      billSetDigest:expected.digest,
    },
    calendar:CALENDAR_DATES.map((date,index)=>{
      const active=index===6
      return {
        date,
        partial:index===0||index===CALENDAR_DATES.length-1,
        netRealizedPnl:active?expected.netRealizedPnl:0,
        markets:active?[{
          instId:expected.market,
          billCount:expected.billCount,
          grossRealizedPnl:expected.grossRealizedPnl,
          tradingFees:expected.tradingFees,
          fundingPnl:expected.fundingPnl,
          netRealizedPnl:expected.netRealizedPnl,
        }]:[],
      }
    }),
    message:`${environment==='DEMO'?'模拟盘':'实盘'}近7天 USDT 线性永续账单已完整核对。`,
  }
}

function strategyIncomeFixture(environment){
  const expected=EXPECTED[environment].income
  return {
    environment,
    currency:'USDT',
    scope:`${environment}_STRATEGIES_7D`,
    from:FROM,
    asOf:AS_OF,
    complete:true,
    unattributedFundingPnl:0,
    unattributedNetRealizedPnl:expected.netRealizedPnl,
    strategies:[],
  }
}

function attributionFixture(environment){
  const expected=EXPECTED[environment].income
  const versionId=environment==='DEMO'?'v-demo-1':'v-real-1'
  const strategyName=environment==='DEMO'?'双均线模拟':'双均线实盘'
  const market=environment==='DEMO'?'BTC-USDT-SWAP':'ETH-USDT-SWAP'
  const manualId=environment==='DEMO'?'102':'202'
  const strategyId=environment==='DEMO'?'101':'201'
  const unmatchedId=environment==='DEMO'?'103':'203'
  const unmatchedIds=environment==='DEMO'?[]:[unmatchedId]
  const fundingIds=environment==='DEMO'?['104']:['204','205']
  const strategyPnl=environment==='DEMO'?10:-1
  const manualPnl=environment==='DEMO'?3.3456:-1.4567
  const fees=environment==='DEMO'?-1:-1
  const net=expected.netRealizedPnl
  const row=(key,label,kind,instId,direction,billCount,grossRealizedPnl,tradingFees,fundingPnl,netRealizedPnl,attributed,extra={})=>({
    key,label,kind,instId,direction,billCount,grossRealizedPnl,tradingFees,fundingPnl,netRealizedPnl,attributed,
    sessionId:null,strategyVersionId:null,strategyName:null,templateId:null,bar:null,
    parametersDigest:null,frozenAt:null,...extra,
  })
  const item=(billId,subType,trade,funding,pnl,fee,attributionKind,reason,matchSource,direction,orderId,clientOrderId,fillId)=>(
    {
      billId,ts:AS_OF_MILLIS-Number(billId),instId:market,subType,trade,funding,pnl,fee,net:pnl+fee,
      balanceChange:pnl+fee,attributionKind,reason,matchSource,
      sessionId:attributionKind==='STRATEGY'?'session-'+environment.toLowerCase():null,
      strategyVersionId:attributionKind==='STRATEGY'?versionId:null,
      strategyName:attributionKind==='STRATEGY'?strategyName:null,
      templateId:attributionKind==='STRATEGY'?'double-ma':null,
      bar:attributionKind==='STRATEGY'?'4H':null,direction,orderId,clientOrderId,fillId,
      price:100,volume:1,
    }
  )
  const items=[
    item(strategyId,'3',true,false,strategyPnl,environment==='DEMO'?-1:-0.5,'STRATEGY',
      'ORDER_MATCHED','BILL_ID','LONG','o-'+strategyId,'c-'+strategyId,'t-'+strategyId),
    item(manualId,'5',true,false,manualPnl,environment==='DEMO'?0:-0.5,'MANUAL',
      'ORDER_NOT_OWNED_BY_STRATEGY','BILL_ID','SHORT','manual-'+manualId,'manual-c-'+manualId,'t-'+manualId),
    ...unmatchedIds.map(id=>item(id,'3',true,false,0,0,'UNMATCHED','FILL_NOT_FOUND','NONE',
      'UNATTRIBUTED','missing-'+id,null,null)),
    ...fundingIds.map(id=>item(id,'173',false,true,0,0,'FUNDING_UNALLOCATED',
      'FUNDING_MULTIPLE_STRATEGY_VERSIONS','NONE','UNATTRIBUTED',null,null,null)),
  ]
  const manualNet=manualPnl+(environment==='DEMO'?0:-0.5)
  const strategyNet=strategyPnl+(environment==='DEMO'?-1:-0.5)
  const actualTradeCount=items.filter(entry=>entry.trade).length
  const actualFundingCount=items.filter(entry=>entry.funding).length
  return {
    currency:'USDT',scope:'INCOME_ATTRIBUTION_7D',environment,from:FROM,asOf:AS_OF,asOfMillis:AS_OF_MILLIS,
    complete:true,billCount:items.length,tradeBillCount:actualTradeCount,fundingBillCount:actualFundingCount,
    netRealizedPnl:net,grossRealizedPnl:expected.grossRealizedPnl,tradingFees:expected.tradingFees,
    fundingPnl:expected.fundingPnl,fillCount:2,fillDuplicateIgnoredCount:0,fillScanComplete:true,
    fillSetDigest:digest('9'),billSetDigest:expected.digest,accountId:`okx-${environment.toLowerCase()}-fixture`,
    dimensions:{
      market:{
        dimension:'MARKET',attributedNet:0,unattributedNet:net,totalNet:net,difference:0,reconciles:true,
        rows:[row(market,market,'STRATEGY',market,'LONG',items.length,expected.grossRealizedPnl,
          expected.tradingFees,expected.fundingPnl,net,false,{strategyVersionId:versionId})],
      },
      direction:{
        dimension:'DIRECTION',attributedNet:strategyNet,unattributedNet:net-strategyNet,totalNet:net,
        difference:0,reconciles:true,
        rows:[
          row('LONG','多头 / 买入','STRATEGY',market,'LONG',1,strategyPnl,environment==='DEMO'?-1:-0.5,0,
            strategyNet,true,{
              sessionId:'session-'+environment.toLowerCase(),strategyVersionId:versionId,strategyName,
              templateId:'double-ma',bar:'4H',parametersDigest:digest('8'),frozenAt:FROM,
            }),
          row('SHORT','空头 / 卖出','MANUAL',market,'SHORT',1,manualPnl,environment==='DEMO'?0:-0.5,0,
            manualNet,false),
          row('UNATTRIBUTED','无方向或未归属','FUNDING_UNALLOCATED',market,'UNATTRIBUTED',
            fundingIds.length+unmatchedIds.length,0,0,0,0,false),
        ],
      },
      strategy:{
        dimension:'STRATEGY',attributedNet:strategyNet,unattributedNet:net-strategyNet,totalNet:net,
        difference:0,reconciles:true,
        rows:[
          row(versionId,strategyName,'STRATEGY',market,'LONG',1,strategyPnl,environment==='DEMO'?-1:-0.5,0,
            strategyNet,true,{
              sessionId:'session-'+environment.toLowerCase(),strategyVersionId:versionId,strategyName,
              templateId:'double-ma',bar:'4H',parametersDigest:digest('8'),frozenAt:FROM,
            }),
          row('MANUAL','人工交易','MANUAL',market,'SHORT',1,manualPnl,environment==='DEMO'?0:-0.5,0,
            manualNet,false),
          ...unmatchedIds.map(()=>row('UNMATCHED','未唯一匹配','UNMATCHED',market,'UNATTRIBUTED',1,0,0,0,0,false)),
          row('FUNDING_UNALLOCATED','无法拆分的资金费','FUNDING_UNALLOCATED',market,'UNATTRIBUTED',
            fundingIds.length,0,0,0,0,false),
        ],
      },
    },
    items,
    reasons:[
      {code:'ORDER_MATCHED',label:'唯一匹配',kind:'STRATEGY',billCount:1,netRealizedPnl:strategyNet},
      {code:'ORDER_NOT_OWNED_BY_STRATEGY',label:'人工交易',kind:'MANUAL',billCount:1,netRealizedPnl:manualNet},
      ...(unmatchedIds.length?[{code:'FILL_NOT_FOUND',label:'找不到唯一成交',kind:'UNMATCHED',
        billCount:unmatchedIds.length,netRealizedPnl:0}]:[]),
      {code:'FUNDING_MULTIPLE_STRATEGY_VERSIONS',label:'同合约多个策略版本',kind:'FUNDING_UNALLOCATED',
        billCount:fundingIds.length,netRealizedPnl:0},
    ],
    frozenVersions:[{
      versionId,sessionId:'session-'+environment.toLowerCase(),strategyName,templateId:'double-ma',
      instId:market,bar:'4H',parametersDigest:digest('8'),frozenAt:FROM,snapshotSource:'SESSION_CREATED_AT',
    }],
    message:'三个维度各自独立核对，不能跨维度相加。',
  }
}

function execution({price,contracts,contractValue}){
  const baseQuantity=contracts*contractValue
  return {
    price,
    contracts,
    contractValue,
    baseQuantity,
    notionalUsdt:price*baseQuantity,
    source:'FILL_HISTORY',
  }
}

function arrivalReference({bid,ask,side,billTs,usedForExecutionEstimate,reason}){
  const quoteAtMillis=billTs-2000
  const mid=(bid+ask)/2
  const quotedSpreadPrice=ask-bid
  return {
    source:'ARRIVAL_BOOK',
    usedForExecutionEstimate,
    reason,
    quoteAt:new Date(quoteAtMillis).toISOString(),
    quoteAtMillis,
    quoteLagMillis:billTs-quoteAtMillis,
    bid,
    ask,
    mid,
    nearTouch:side==='BUY'?ask:bid,
    quotedSpreadPrice,
    quotedSpreadBps:quotedSpreadPrice/mid*10000,
  }
}

function estimateTradeCost(item){
  const baseQuantity=item.execution.contracts*item.execution.contractValue
  const halfSpreadPrice=(item.reference.ask-item.reference.bid)/2
  const residualPrice=item.side==='BUY'
    ? item.execution.price-item.reference.ask
    : item.reference.bid-item.execution.price
  const totalDeviationPrice=halfSpreadPrice+residualPrice
  return {
    benchmark:'ORDER_INTENT_QUOTE_MID',
    costSign:'POSITIVE_ADVERSE',
    includedInActualNet:false,
    halfSpreadBps:halfSpreadPrice/item.reference.mid*10000,
    halfSpreadUsdt:halfSpreadPrice*baseQuantity,
    slippageBps:residualPrice/item.reference.mid*10000,
    slippageUsdt:residualPrice*baseQuantity,
    totalDeviationBps:totalDeviationPrice/item.reference.mid*10000,
    totalDeviationUsdt:totalDeviationPrice*baseQuantity,
  }
}

function tradeItem({
  billId,
  billTs,
  instId,
  orderId,
  exchangeTradeId,
  fillId,
  positionEffect,
  side,
  realizedPnl,
  feeSigned,
  executionDetail,
  reference,
  estimateUnavailableReason,
}){
  const netAfterFee=realizedPnl+feeSigned
  const item={
    billId,
    billTs,
    instId,
    orderId,
    clientOrderId:`client-${billId}`,
    exchangeTradeId,
    fillId,
    positionEffect,
    side,
    actual:{
      realizedPnl,
      feeSigned,
      balanceChange:netAfterFee,
      netAfterFee,
    },
    execution:executionDetail,
    reference,
    estimated:null,
    estimateUnavailableReason,
    reconciliation:{
      fillMatched:true,
      billIdMatched:true,
      feeMatched:true,
      realizedPnlMatched:true,
      priceQuantityMatched:true,
      reconciled:true,
    },
  }
  if(estimateUnavailableReason===null) item.estimated=estimateTradeCost(item)
  return item
}

function tradeCostFixture(environment){
  const expected=EXPECTED[environment].tradeCost
  const instId=EXPECTED[environment].income.market
  const unavailableTs=AS_OF_MILLIS-(environment==='DEMO'?6000:7000)
  const estimatedTs=AS_OF_MILLIS-(environment==='DEMO'?5000:4000)
  const unavailableReference=environment==='DEMO'
    ? arrivalReference({
      bid:99.8,
      ask:100,
      side:'SELL',
      billTs:unavailableTs,
      usedForExecutionEstimate:false,
      reason:expected.unavailableReason,
    })
    : null
  const unavailable=tradeItem({
    billId:expected.unavailableBillId,
    billTs:unavailableTs,
    instId,
    orderId:`order-${expected.unavailableBillId}`,
    exchangeTradeId:null,
    fillId:`fill-${expected.unavailableBillId}`,
    positionEffect:environment==='DEMO'?'CLOSE':'OPEN',
    side:environment==='DEMO'?'SELL':'BUY',
    realizedPnl:expected.unavailableRealizedPnl,
    feeSigned:expected.unavailableFeeSigned,
    executionDetail:environment==='DEMO'
      ? execution({price:99.8,contracts:1,contractValue:0.5})
      : execution({price:197.5,contracts:2,contractValue:2}),
    reference:unavailableReference,
    estimateUnavailableReason:expected.unavailableReason,
  })
  const estimatedReference=environment==='DEMO'
    ? arrivalReference({
      bid:99.5,
      ask:100.5,
      side:'BUY',
      billTs:estimatedTs,
      usedForExecutionEstimate:true,
      reason:null,
    })
    : arrivalReference({
      bid:199,
      ask:201,
      side:'SELL',
      billTs:estimatedTs,
      usedForExecutionEstimate:true,
      reason:null,
    })
  const estimated=tradeItem({
    billId:expected.estimatedBillId,
    billTs:estimatedTs,
    instId,
    orderId:`order-${expected.estimatedBillId}`,
    exchangeTradeId:`exchange-${expected.estimatedBillId}`,
    fillId:`fill-${expected.estimatedBillId}`,
    positionEffect:environment==='DEMO'?'OPEN':'CLOSE',
    side:environment==='DEMO'?'BUY':'SELL',
    realizedPnl:expected.realizedPnl,
    feeSigned:expected.feeSigned,
    executionDetail:environment==='DEMO'
      ? execution({price:101,contracts:2,contractValue:0.5})
      : execution({price:198.5,contracts:3,contractValue:2}),
    reference:estimatedReference,
    estimateUnavailableReason:null,
  })
  const items=[estimated,unavailable]
  return {
    environment,
    currency:'USDT',
    scope:'TRADE_COST_7D',
    from:FROM,
    asOf:AS_OF,
    asOfMillis:AS_OF_MILLIS,
    complete:true,
    costTreatment:'BILL_ACTUAL_PLUS_ANALYSIS_ONLY_ESTIMATE',
    fundingTreatment:'ACCOUNT_FUNDING_NOT_ALLOCATED_TO_FILL',
    estimatePolicy:{
      source:'PERSISTED_ORDER_INTENT_ARRIVAL_BOOK',
      maxQuoteAgeMillis:65000,
      immediatePolicies:['FOK_ENTRY','IOC_EXIT'],
      passiveOrdersEstimated:false,
      positiveSign:'ADVERSE',
    },
    billSetDigest:expected.billSetDigest,
    fillSetDigest:expected.fillSetDigest,
    fillScanComplete:true,
    fillDuplicateIgnoredCount:0,
    tradeBillCount:items.length,
    fillCount:items.length,
    itemCount:items.length,
    matchedFillCount:items.length,
    estimatedCount:items.filter(item=>item.estimated!==null).length,
    truncated:false,
    items,
    message:'近7天成交账单已与成交历史核对，估算仅用于分析。',
  }
}

let errorMode='complete'
let operator=true
let researchRun={status:'QUEUED',progress:0,finishedAt:null,result:null}

function researchJobFixture(){
  const now=Date.now()
  return {
    jobId:'job-1',
    jobType:'BTC_MARKET_STATE_4H',
    instId:'BTC-USDT-SWAP',
    bar:'4H',
    status:researchRun.status,
    progress:researchRun.progress,
    attempt:researchRun.status==='QUEUED'?0:1,
    maxAttempts:3,
    idempotencyKey:'web-fixture-0001',
    inputDigest:'sha256:'+'a'.repeat(64),
    algorithmVersion:'btc-4h-market-state-v1',
    createdAt:new Date(now-5000).toISOString(),
    startedAt:researchRun.status==='QUEUED'?null:new Date(now-4000).toISOString(),
    finishedAt:researchRun.finishedAt,
    cancelRequested:false,
    dataRange:{start:new Date(now-86400000).toISOString(),end:new Date(now-14400000).toISOString()},
    result:researchRun.result,
    error:null,
  }
}

function priceBehaviorObservationFixture(){
  const now=Date.now()
  const cutoff=new Date(now-36*60*60*1000).toISOString()
  return {
    id:105,
    instId:'BTC-USDT-SWAP',
    timeframe:'4H',
    dataCutoffAt:cutoff,
    observedAt:new Date(now-35*60*60*1000).toISOString(),
    direction:'LONG',
    triggerType:'SUPPORT_RECLAIM_LONG',
    sourceStatus:'OPPORTUNITY',
    rejectionReason:null,
    zoneVersion:'zones-v1',
    evaluationVersion:'price-behavior-v1',
    horizonBars:6,
    outcome:'BREAKOUT',
    outcomeDetail:'窗口内收盘达到目标。',
    windowComplete:true,
    barsAvailable:6,
    overlapSkipped:false,
    dataSource:'OKX_PUBLIC',
    sourceObservationId:98,
    sourceInputDigest:'a'.repeat(64),
    firstTaskId:'pb-fixture-1',
    lastTaskId:'pb-fixture-1',
    window:{startAt:cutoff,endAt:new Date(Date.parse(cutoff)+6*4*60*60*1000).toISOString(),barsExpected:6,barsAvailable:6,complete:true},
    inputWindow:{startAt:new Date(Date.parse(cutoff)-61*4*60*60*1000).toISOString(),endAt:cutoff,bars:61,digest:'b'.repeat(64),sourceDigest:'a'.repeat(64),rebuildStatus:'MATCHED'},
    performance:{maxFavorableExcursion:0.042,maxAdverseExcursion:-0.011,forwardReturn:0.032},
    signalClose:101.2,triggerPrice:99,invalidPrice:96,targetPrice:108,
    zones:{support:{center:100,lower:98,upper:102,count:5},resistance:{center:110,lower:108,upper:112,count:4},base:{support:{center:99,lower:97,upper:101,count:0},resistance:{center:111,lower:109,upper:113,count:0}}},
    plans:[{direction:'LONG',trigger:99,invalid:96,target:108,confirmed:true},{direction:'SHORT',trigger:109,invalid:112,target:101,confirmed:false}],
    firstEvaluatedAt:new Date(now-30*60*60*1000).toISOString(),
    updatedAt:new Date(now-30*60*60*1000).toISOString(),
  }
}

function requestedEnvironment(path){
  return path.startsWith('/api/quant/real/')?'REAL':'DEMO'
}

function fixture(rawPath){
  const path=rawPath.split('?')[0]
  const now=Date.now()
  const environment=requestedEnvironment(path)
  const dataEnvironment=errorMode==='environment'
    ? (environment==='REAL'?'DEMO':'REAL')
    : environment
  const net=EXPECTED[environment].income.netRealizedPnl
  const connection={connected:true,environment,posMode:'net_mode'}
  const account={equity:200+net,available:100,valuationComplete:true,frozen:3,unrealizedPnl:0}
  if(path==='/api/auth/session')return {
    user:{
      username:'local-test',
      accountId:'00000000-0000-0000-0000-000000000000',
      canTrade:operator,
      canTradeDemo:true,
      readOnly:!operator,
    },
    csrfToken:'test',
  }
  if(path.startsWith('/api/crypto/instrument-availability'))return Object.fromEntries(
    new URL(rawPath,'http://localhost').searchParams.get('instIds').split(',').map(id=>[id,'available']))
  if(path.startsWith('/api/crypto/opportunities'))return {role:'OBSERVATION_ONLY',timeframe:'4H',algorithmVersion:'zones-v1',items:[]}
  if(path==='/api/system/okx')return {
    editable:true,
    demo:{
      configured:true,
      checked:true,
      readable:true,
      tradePermission:false,
      permissions:['read_only'],
      accountLevel:'2',
      positionMode:'net_mode',
      accountHint:'****test',
      checkedAt:now,
      message:'只读连接与权限检查完成。',
    },
    real:{
      configured:false,
      checked:false,
      readable:false,
      tradePermission:false,
      permissions:[],
      message:'尚未进行只读连接检查。',
    },
  }
  if(path==='/api/quant/research/status')return {
    enabled:true,
    jobsEnabled:true,
    scheduleEnabled:false,
    configured:true,
    service:{
      available:true,
      service:'coinscope-research-api',
      version:'research-0.1.0-fixture',
      queueLength:0,
      oldestWaitingSeconds:0,
      workerHeartbeatAt:new Date(now).toISOString(),
      workerHeartbeatAgeSeconds:1,
      workerHealthy:true,
      lastSuccessAt:new Date(now).toISOString(),
      error:null,
    },
    schedule:{
      instId:'BTC-USDT-SWAP',
      bar:'4H',
      lastClosedAt:new Date(now).toISOString(),
      lastAttemptAt:null,
      lastSuccessAt:null,
      lastJobId:null,
      lastError:null,
    },
    checkedAt:new Date(now).toISOString(),
  }
  if(path==='/api/quant/research/price-behavior/status')return {
    taskType:'PRICE_BEHAVIOR',enabled:true,readEnabled:true,runEnabled:true,scheduleEnabled:false,typeEnabled:true,
    algorithmVersion:'price-behavior-v1',zoneVersion:'zones-v1',forwardBars:6,
    limits:{minHorizon:1,maxHorizon:24,maxObservations:200,maxRangeDays:31},
    instruments:['BTC-USDT-SWAP','XAU-USDT-SWAP','QQQ-USDT-SWAP','SPY-USDT-SWAP'],
    typeSetting:{taskType:'PRICE_BEHAVIOR',enabled:true,updatedBy:'operator',updatedAt:new Date(now).toISOString()},
  }
  if(path==='/api/quant/research/price-behavior/summary')return {
    enabled:true,scope:'PRICE_BEHAVIOR',from:new Date(now-30*86400000).toISOString(),to:new Date(now).toISOString(),
    horizonBars:6,algorithmVersion:'price-behavior-v1',zoneVersion:'zones-v1',
    markets:[{
      instId:'BTC-USDT-SWAP',
      directions:[
        {direction:'LONG',triggered:4,breakout:2,invalidated:1,reversed:0,unresolved:1,pending:1,dataGap:0,overlapSkipped:1,rebuild:{matched:4,mismatch:0,unavailable:0,unverified:0},performance:{resolved:4,meanFavorableExcursion:0.02,meanAdverseExcursion:-0.01,meanForwardReturn:0.015}},
        {direction:'SHORT',triggered:2,breakout:1,invalidated:1,reversed:0,unresolved:0,pending:0,dataGap:0,overlapSkipped:0,rebuild:{matched:2,mismatch:0,unavailable:0,unverified:0},performance:{resolved:2,meanFavorableExcursion:0.01,meanAdverseExcursion:-0.02,meanForwardReturn:0.005}},
      ],
      noSignal:1,rejected:0,rejectedReasons:{},
    }],
    totals:{triggered:6,resolved:6,pending:1,dataGap:0,observations:7},
  }
  if(path==='/api/quant/research/price-behavior/observations')return {
    enabled:true,horizonBars:6,total:1,limit:50,offset:0,items:[priceBehaviorObservationFixture()],
  }
  if(path==='/api/quant/research/price-behavior/observations/105')return priceBehaviorObservationFixture()
  if(path==='/api/quant/research/price-behavior/tasks')return {items:[],total:0}
  if(path==='/api/quant/research/jobs')return {jobs:[researchJobFixture()],count:1,idempotencyKey:'web-fixture-0001'}
  if(path==='/api/quant/research/jobs/job-1')return researchJobFixture()
  if(path==='/api/system/health')return {
    started:now-100000,
    at:now,
    sampledAt:now,
    status:'HEALTHY',
    version:'test-1',
    build:{version:'test-1',revision:'fixture',builtAt:'fixture'},
    heapMax:2**30,
    heapUsed:2**29,
    cpu:0.04,
    components:{
      database:{status:'UP',message:'数据库连通。',checkedAt:now,latencyMs:2},
      market:{
        status:'UP',
        message:'至少一个行情源可用。',
        checkedAt:now,
        okx:{status:'UP',message:'OKX 行情时间正常。',checkedAt:now,observedAt:now},
        jin10:{status:'UP',message:'辅助行情报价正常。',checkedAt:now,observedAt:now},
      },
      runner:{status:'UP',message:'量化运行服务连通。',checkedAt:now},
      tasks:{
        status:'UP',
        message:'后台任务心跳正常。',
        checkedAt:now,
        items:['strategy-demo','strategy-real'].map(id=>({
          id,
          label:id==='strategy-demo'?'模拟盘策略轮询':'实盘策略轮询',
          status:'UP',
          message:'任务心跳正常。',
          lastAttemptAt:now,
          lastSuccessAt:now,
        })),
      },
    },
  }
  if(/^\/api\/quant\/(live|real)\/risk$/.test(path))return {
    environment,
    accountId:'00000000-0000-0000-0000-000000000000',
    at:now,
    status:'READY',
    newRiskAllowed:true,
    protection:{active:false,reduceOnlyAllowed:true,pendingReconciliation:[]},
    account:{equity:200,available:180,frozen:0,unrealizedPnl:0,occupiedUsdt:20,availableBufferRatio:0.9},
    exposure:{positionGrossUsdt:0,pendingOpeningUsdt:0,pendingReduceOnlyUsdt:0,grossRiskUsdt:0,netUsdt:0,unknown:false},
    budget:{limitUsdt:200,remainingUsdt:200,usageRatio:0,minimumAvailableBufferUsdt:60},
    freshness:{
      accountCheckedAt:new Date(now).toISOString(),
      oldestMarketTickAt:null,
      oldestReconciliationAt:null,
      limits:{marketStaleSeconds:30},
    },
    reconciliation:{matchedSessions:0,mismatched:[]},
    blockers:[],
  }
  if(/^\/api\/quant\/(live|real)\/protection$/.test(path))return {
    environment,
    accountId:'00000000-0000-0000-0000-000000000000',
    active:false,
    reason:null,
    triggeredAt:null,
    resumedAt:null,
    reduceOnlyAllowed:true,
    pendingReconciliation:[],
  }
  if(/^\/api\/quant\/(live|real)\/alerts(?:\?|$)/.test(rawPath))return {environment,at:now,items:[]}
  if(/^\/api\/quant\/(live|real)\/orders(?:\?|$)/.test(rawPath))return {environment,at:now,items:[]}
  if(/^\/api\/quant\/(live|real)\/sessions\/[^/]+\/evidence$/.test(path))return {
    environment,
    session:{sessionId:'fixture',instId:'BTC-USDT-SWAP',bar:'4H',status:'STOPPED',updatedAt:new Date(now).toISOString()},
    requestIds:[],
    orders:[],
    trades:[],
    positions:[],
    exitOrders:[],
    bills:{complete:false},
    complete:false,
    missing:['暂无证据'],
  }
  if(path.endsWith('/strategy-income'))return strategyIncomeFixture(dataEnvironment)
  if(path.endsWith('/equity-history'))return equityHistoryFixture(dataEnvironment)
  if(path.endsWith('/capital-efficiency'))return capitalEfficiencyFixture(dataEnvironment)
  if(path==='/api/quant/live/forward-observations')return forwardValidationFixture().overview
  if(/^\/api\/quant\/live\/forward-observations\/[^/]+$/.test(path))return forwardValidationFixture().report
  if(path.endsWith('/income-attribution')){
    if(errorMode==='incomplete')return {
      currency:'USDT',scope:'INCOME_ATTRIBUTION_7D',environment:dataEnvironment,from:FROM,asOf:AS_OF,
      asOfMillis:AS_OF_MILLIS,complete:false,message:'成交历史未完整读取，盈利来源暂不归因。',
    }
    const data=attributionFixture(dataEnvironment)
    if(errorMode==='arithmetic')data.dimensions.market.totalNet+=0.01
    return data
  }
  if(path.endsWith('/income')){
    const data=incomeFixture(dataEnvironment)
    if(errorMode==='arithmetic'){
      data.netRealizedPnl+=0.01
    }
    if(errorMode==='incomplete'){
      data.complete=false
      data.message='账单未完整读取，金额待核对。'
    }
    return data
  }
  if(path.endsWith('/trade-costs')){
    const data=tradeCostFixture(dataEnvironment)
    if(errorMode==='arithmetic') data.items.find(item=>item.estimated!==null).actual.balanceChange+=0.01
    if(errorMode==='incomplete'){
      data.complete=false
      data.message='成交历史未完整读取，金额待核对。'
    }
    return data
  }
  if(path.endsWith('/overview'))return {
    connection,
    environment,
    account,
    at:now,
    positions:[{
      volume:-1,
      instId:'BTC-USDT-SWAP',
      averagePrice:100,
      unrealizedPnl:-1,
      quoteTime:new Date(now).toISOString(),
    }],
    pending:[{
      orderId:'demo',
      instId:'SPY-USDT-SWAP',
      direction:'LONG',
      status:'PARTTRADED',
      type:'LIMIT',
      averageFillPrice:99,
      volume:2,
      traded:1,
      price:100,
      updatedAt:new Date(now).toISOString(),
    }],
  }
  if(path.includes('/state')&&new URL(rawPath,'http://localhost').searchParams.get('view')==='summary')return []
  if(path.endsWith('/state'))return {connection,sessions:[],exchange:{account,positions:[],orders:[]},instruments:[]}
  if(path.includes('/history/page')){
    const step=new URL(rawPath,'http://localhost').searchParams.get('bar')==='15m'?900000:14400000
    return {
      candles:Array.from({length:130},(_,index)=>({
        datetime:new Date((Math.floor(now/step)-130+index)*step).toISOString(),
        confirmed:true,
        open:100,
        high:103,
        low:98,
        close:101,
        volume:15,
      })),
    }
  }
  if(path.includes('/watchlist'))return []
  return {}
}

const requests=[]
const repositoryRoot=resolve(fileURLToPath(new URL('../..',import.meta.url)))
const api=http.createServer((req,res)=>{
  requests.push(req.method+' '+req.url)
  const parsed=new URL(req.url,'http://localhost')
  const path=parsed.pathname
  const json=body=>{
    res.writeHead(200,{'Content-Type':'application/json','Cache-Control':'no-store'})
    res.end(JSON.stringify(body))
  }
  if(req.method==='POST'&&(path==='/api/quant/research/jobs'||path==='/api/quant/research/jobs/job-1/cancel')){
    req.resume()
    req.on('end',()=>{
      if(path==='/api/quant/research/jobs'){
        researchRun={status:'RUNNING',progress:10,finishedAt:null,result:null}
        json({
          jobId:'job-1',status:'QUEUED',jobType:'BTC_MARKET_STATE_4H',instId:'BTC-USDT-SWAP',bar:'4H',
          idempotencyKey:'web-fixture-0001',inputDigest:'sha256:'+'a'.repeat(64),
          algorithmVersion:'btc-4h-market-state-v1',createdAt:new Date().toISOString(),reused:false,
        })
      }else{
        json({
          jobId:'job-1',accepted:true,status:'CANCEL_REQUESTED',cancelRequested:true,
          at:new Date().toISOString(),
        })
      }
    })
    return
  }
  if(req.method==='GET'&&path==='/api/quant/research/jobs/job-1/events'){
    const after=Number(parsed.searchParams.get('after')??-1)
    res.writeHead(200,{'Content-Type':'text/event-stream','Cache-Control':'no-store','Connection':'keep-alive','X-Accel-Buffering':'no'})
    let closed=false
    req.on('close',()=>{closed=true})
    const emit=(sequence,payload)=>{
      if(closed||res.writableEnded)return
      res.write(`id: ${sequence}\nevent: job\ndata: ${JSON.stringify(payload)}\n\n`)
    }
    if(after<1){
      researchRun={status:'RUNNING',progress:45,finishedAt:null,result:null}
      emit(1,{sequence:1,jobId:'job-1',status:'RUNNING',progress:45})
    }
    setTimeout(()=>{
      if(after<2){
        researchRun={
          status:'SUCCEEDED',
          progress:100,
          finishedAt:new Date().toISOString(),
          result:{instId:'BTC-USDT-SWAP',bar:'4H',regime:{state:'trend'},available:true,executionMode:'research'},
        }
        emit(2,{sequence:2,jobId:'job-1',status:'SUCCEEDED',progress:100,result:researchRun.result})
      }
      if(!res.writableEnded)res.end()
    },120)
    return
  }
  json(fixture(req.url))
}).listen(0,'127.0.0.1')
await once(api,'listening')
const target='http://127.0.0.1:'+api.address().port
const app=createProductionServer({
  root:process.argv[2]?resolve(process.argv[2]):resolve(repositoryRoot,'frontend/dist'),
  apiTarget:target,
  researchTarget:target,
  wsTarget:target.replace('http:','ws:'),
})
app.server.listen(0,'127.0.0.1')
await once(app.server,'listening')
const url='http://127.0.0.1:'+app.server.address().port
const out=resolve(repositoryRoot,'output/playwright/v12-modules')
await mkdir(out,{recursive:true})
const results=[]

async function writeResults(browserVersion){
  await writeFile(resolve(out,'results.json'),JSON.stringify({
    generatedAt:new Date().toISOString(),
    browserVersion,
    fixture:{asOf:AS_OF,asOfMillis:AS_OF_MILLIS,from:FROM,expected:EXPECTED},
    results,
  },null,2)+'\n')
}

async function waitExactTexts(locator,expected,label){
  const deadline=Date.now()+7000
  let actual=[]
  while(Date.now()<deadline){
    actual=await locator.allTextContents()
    if(JSON.stringify(actual)===JSON.stringify(expected))return
    await new Promise(resolve=>setTimeout(resolve,100))
  }
  assert.deepEqual(actual,expected,label)
}

async function waitInnerText(locator,expected,label){
  const deadline=Date.now()+7000
  let actual=''
  while(Date.now()<deadline){
    actual=(await locator.innerText()).trim()
    if(actual===expected)return actual
    await new Promise(resolve=>setTimeout(resolve,100))
  }
  assert.equal(actual,expected,label)
  return actual
}

async function waitForTexts(locator,expected,label){
  const deadline=Date.now()+7000
  let actual=[]
  while(Date.now()<deadline){
    actual=await locator.allTextContents()
    if(JSON.stringify(actual.slice(0,expected.length))===JSON.stringify(expected))return actual
    await new Promise(resolve=>setTimeout(resolve,100))
  }
  assert.deepEqual(actual.slice(0,expected.length),expected,label)
  return actual
}

async function assertEquityHistory(root,environment,width){
  const expected=EQUITY_EXPECTED[environment]
  const section=root.locator('.quant-equity-history')
  await section.waitFor()
  await waitExactTexts(section.locator('.income-values').nth(0).locator('strong'),
    ['2','1','0','1'],`${environment} equity coverage ${width}`)
  const latest=await waitForTexts(section.locator('.income-values').nth(1).locator('strong'),[
    expected.lastEquity.toLocaleString('en-US',{maximumFractionDigits:8}),
    signedText(expected.adjusted),
    expected.marginUsed.toLocaleString('en-US',{maximumFractionDigits:8}),
  ],`${environment} equity latest ${width}`)
  assert.match(latest[3],/\d{2}:\d{2}/)
  await section.locator('.quant-equity-canvas canvas').first().waitFor()
  const text=await section.innerText()
  assert.match(text,/不可直接相减/)
  assert.match(text,/剔除划转后的变化/)
  await section.locator('.income-details summary').click()
  const detailText=await section.innerText()
  assert.match(detailText,/1 个时间桶/)
  assert.match(detailText,/该时间桶没有采样记录/)
  return {
    coverage:await section.locator('.income-values').nth(0).locator('strong').allTextContents(),
    latest,
  }
}

async function assertCapitalEfficiency(root,environment,width){
  const expected=CAPITAL_EXPECTED[environment]
  const income=EXPECTED[environment].income
  const section=root.locator('.quant-capital-efficiency')
  await section.waitFor()
  const average=await waitInnerText(section.locator('[data-testid="capital-average"]'),
    expected.average.toLocaleString('en-US',{maximumFractionDigits:8}),
    `${environment} capital average ${width}`)
  const net=await waitInnerText(section.locator('[data-testid="capital-net"]'),
    signedText(income.netRealizedPnl),`${environment} capital net ${width}`)
  const percentText=`${expected.percent>0?'+':''}${expected.percent.toLocaleString('en-US',{maximumFractionDigits:6})}%`
  const efficiency=await waitInnerText(section.locator('[data-testid="capital-efficiency-value"]'),
    percentText,`${environment} capital efficiency ${width}`)
  const coverage=await waitInnerText(section.locator('[data-testid="capital-coverage"]'),
    '7 天=604,800 秒',`${environment} capital coverage ${width}`)
  const text=await section.innerText()
  for(const label of ['时间窗','有效覆盖时长','资金占用时间','平均占用保证金','同期净收益','区间效率','USDT','不年化',
    '已覆盖段','有效区间内没有保证金缺口','已提交覆盖水位','流水指纹']){
    assert.match(text,new RegExp(label),`${environment} capital label ${label} ${width}`)
  }
  const hours=(expected.average*604800/3600).toLocaleString('en-US',{maximumFractionDigits:8})
  assert.match(text,new RegExp(`\\+?${hours.replaceAll(',',',')} USDT·小时`))
  assert.match(text,new RegExp(signedText(income.transferIn).replace('+','\\+')))
  assert.match(text,new RegExp(income.digest))
  assert.equal(await section.locator('.capital-metrics > div').count(),6)
  assert.equal(await section.locator('.formula-grid > div').count(),3)
  return {average,net,efficiency,coverage,hours}
}

async function assertIncome(root,environment,width){
  const expected=EXPECTED[environment].income
  const mainValues=root.locator('.income-values').first().locator('strong')
  await waitExactTexts(mainValues,[
    signedText(expected.netRealizedPnl),
    signedText(expected.grossRealizedPnl),
    signedText(expected.tradingFees),
    signedText(expected.fundingPnl),
  ],`${environment} income totals ${width}`)
  const transferValues=root.locator('.transfer-values strong')
  await waitExactTexts(transferValues,[
    signedText(expected.transferIn),
    signedText(expected.transferOut),
    signedText(expected.netExternalFlow),
  ],`${environment} transfers ${width}`)
  await root.locator('.calendar button').nth(6).click()
  await root.locator('.income-table-wrap tbody th').filter({hasText:expected.market}).first().waitFor()
  const reconciliation=root.locator('.income-details').filter({hasText:'逐笔对账与流水去重'}).first()
  await reconciliation.locator('summary').click()
  const counts=[
    expected.tradeBillCount,
    expected.fundingBillCount,
    expected.transferInCount,
    expected.transferOutCount,
    0,
    expected.duplicateIgnoredCount,
  ].map(String)
  await waitExactTexts(reconciliation.locator('.reconciliation-grid strong'),counts,`${environment} reconciliation ${width}`)
  assert.equal(await reconciliation.locator('code').innerText(),expected.digest)
  const reconciliationText=await reconciliation.innerText()
  assert.match(reconciliationText,/公式差额 0 USDT/)
  assert.match(reconciliationText,/未解释差额 0 USDT/)
  assert.match(reconciliationText,new RegExp(`唯一账单 ${expected.uniqueBillCount} 笔`))
  assert.match(reconciliationText,new RegExp(`账单余额变动 ${signedText(expected.reportedBalanceChange).replace('+','\\+')}`))
  return {
    incomeValues:await mainValues.allTextContents(),
    transferValues:await transferValues.allTextContents(),
    reconciliationCounts:counts,
    market:expected.market,
    digest:expected.digest,
  }
}

async function assertAttribution(root,environment,width){
  const section=root.locator('.attribution-section')
  await section.waitFor()
  await section.locator('summary').click()
  const tabs=section.locator('.attribution-tabs button')
  assert.deepEqual(await tabs.allTextContents(),['市场','方向','策略'],`${environment} attribution tabs ${width}`)
  const intro=await section.innerText()
  assert.match(intro,/不能跨维度相加/)
  assert.match(intro,/各自独立核对/)
  const marketBalance=await section.locator('.attribution-balance').innerText()
  assert.match(marketBalance,/已归因/) 
  assert.match(marketBalance,/未归因/)
  assert.match(marketBalance,/差额 0/)
  await tabs.nth(2).click()
  const rows=section.locator('.attribution-rows tbody tr')
  await rows.filter({hasText:'人工交易'}).first().waitFor()
  await rows.filter({hasText:'人工交易'}).first().click()
  const billId=environment==='DEMO'?'102':'202'
  const flow=section.locator('.attribution-flows tbody tr').filter({hasText:billId}).first()
  await flow.waitFor()
  const flowText=await flow.innerText()
  assert.match(flowText,new RegExp(`manual-${billId}`))
  assert.match(flowText,/ORDER_NOT_OWNED_BY_STRATEGY/)
  const strategyBalance=await section.locator('.attribution-balance').innerText()
  assert.match(strategyBalance,/差额 0/)
  return {
    tabs:await tabs.allTextContents(),
    balance:strategyBalance,
    manualBill:billId,
    manualReason:'ORDER_NOT_OWNED_BY_STRATEGY',
  }
}

async function assertTradeCost(section,environment,width,{selectUnavailable=true}={}){
  const expected=EXPECTED[environment].tradeCost
  const selector=section.locator('.selector select')
  await selector.waitFor()
  await waitExactTexts(section.locator('.audit-grid strong'),['2','2','2','2','1'],`${environment} cost audit ${width}`)
  assert.equal(await selector.inputValue(),'0',`${environment} default estimated selection ${width}`)
  const options=await selector.locator('option').allTextContents()
  assert.match(options[0],/可估算/)
  assert.match(options[1],/估算不可用/)
  const actualValues=section.locator('.actual-values strong')
  const estimatedActual=[
    `${signedText(expected.feeSigned)} USDT`,
    `${signedText(expected.realizedPnl)} USDT`,
    `${signedText(expected.netAfterFee)} USDT`,
    `${signedText(expected.balanceChange)} USDT`,
  ]
  await waitExactTexts(actualValues,estimatedActual,`${environment} actual values ${width}`)
  await waitExactTexts(
    section.locator('.reconciliation-block .detail-grid strong'),
    ['一致','一致','一致','一致','一致','已核对'],
    `${environment} per-trade reconciliation ${width}`,
  )
  const estimateRows=section.locator('.estimate-values > div')
  await waitExactTexts(estimateRows.locator('strong'),[
    `${signedText(expected.halfSpreadBps)} bps`,
    `${signedText(expected.slippageBps)} bps`,
    `${signedText(expected.totalDeviationBps)} bps`,
  ],`${environment} estimate bps ${width}`)
  await waitExactTexts(estimateRows.locator('small'),[
    `${signedText(expected.halfSpreadUsdt)} USDT`,
    `${signedText(expected.slippageUsdt)} USDT`,
    `${signedText(expected.totalDeviationUsdt)} USDT`,
  ],`${environment} estimate amounts ${width}`)
  const estimateBps=await estimateRows.locator('strong').allTextContents()
  const estimateUsdt=await estimateRows.locator('small').allTextContents()
  const reconciliation=await section.locator('.reconciliation-block .detail-grid strong').allTextContents()
  const actualBox=await section.locator('.actual-column').boundingBox()
  const estimateBox=await section.locator('.estimate-column').boundingBox()
  assert.ok(actualBox&&estimateBox,`${environment} cost columns visible ${width}`)
  if(width===1440){
    assert.ok(estimateBox.x>actualBox.x,`desktop cost columns side by side ${environment}`)
    assert.ok(Math.abs(estimateBox.y-actualBox.y)<8,`desktop cost columns aligned ${environment}`)
  }else{
    assert.ok(estimateBox.y>actualBox.y,`mobile cost columns stacked ${environment}`)
  }
  const estimateText=await section.locator('.estimate-column').innerText()
  assert.match(estimateText,/基准 ORDER_INTENT_QUOTE_MID/)
  assert.match(estimateText,/合计复算/)
  assert.match(estimateText,/估算只分析，不再次扣减实际净额；资金费不分配到单笔成交/)
  let unavailable=null
  if(selectUnavailable){
    await selector.selectOption('1')
    const unavailablePanel=section.locator('.estimate-column .unavailable')
    await unavailablePanel.waitFor()
    await unavailablePanel.getByText('估算不可用',{exact:true}).waitFor()
    assert.equal(await unavailablePanel.locator('h4').innerText(),'估算不可用')
    const reasonText=await unavailablePanel.innerText()
    assert.match(reasonText,new RegExp(expected.unavailableReason))
    assert.equal(await section.locator('.estimate-column .estimate-values').count(),0)
    assert.equal(await section.locator('.estimate-column strong').count(),0)
    assert.doesNotMatch(reasonText,/(?:^|\s)[+-]?0(?:\.0+)?\s*(?:bps|USDT)/)
    const unavailableActual=[
      `${signedText(expected.unavailableFeeSigned)} USDT`,
      `${signedText(expected.unavailableRealizedPnl)} USDT`,
      `${signedText(expected.unavailableNetAfterFee)} USDT`,
      `${signedText(expected.unavailableNetAfterFee)} USDT`,
    ]
    await waitExactTexts(actualValues,unavailableActual,`${environment} unavailable actual values ${width}`)
    unavailable={
      selectedIndex:1,
      billId:expected.unavailableBillId,
      reason:expected.unavailableReason,
      estimateVisible:false,
      zeroEstimateVisible:false,
      actualValues:await actualValues.allTextContents(),
    }
  }
  return {
    defaultSelection:{
      selectedIndex:0,
      billId:expected.estimatedBillId,
      label:options[1],
      actualValues:estimatedActual,
      estimateBps,
      estimateUsdt,
      reconciliation,
    },
    unavailable,
  }
}

async function clickAccountRefresh(page){
  await page.locator('.exchange .status button').filter({hasText:'刷新'}).click()
}

async function assertClearedErrors(page,label){
  const incomeAlert=page.locator('.quant-income [role=alert]').filter({hasText:'实际收益暂未更新'})
  const costAlert=page.locator('.trade-costs [role=alert]').filter({hasText:'交易成本暂未更新'})
  await incomeAlert.waitFor()
  await costAlert.waitFor()
  await waitExactTexts(page.locator('.quant-income .income-values').first().locator('strong'),['—','—','—','—'],`${label} income cleared`)
  assert.equal(await page.locator('.trade-costs .cost-columns').count(),0,`${label} cost cleared`)
  const deskText=await page.locator('.account-desk').innerText()
  assert.doesNotMatch(deskText,/-3\.4567|-2\.4567|1796\.5433|2,400|\+75 bps|\+9 USDT/)
  return {
    incomeAlert:await incomeAlert.innerText(),
    costAlert:await costAlert.innerText(),
    incomeValues:await page.locator('.quant-income .income-values').first().locator('strong').allTextContents(),
    costColumns:0,
  }
}

async function assertIncompletePanels(page,label){
  const incomeSection=page.locator('.quant-income')
  await incomeSection.getByText('待核对账单范围').waitFor()
  await waitExactTexts(incomeSection.locator('.income-values').first().locator('strong'),['—','—','—','—'],`${label} income incomplete`)
  const costSection=page.locator('.trade-costs')
  await costSection.getByText('交易成本待核对',{exact:true}).waitFor()
  assert.equal(await costSection.locator('.cost-columns').count(),0,`${label} incomplete cost hidden`)
  const text=await page.locator('.account-desk').innerText()
  assert.doesNotMatch(text,/-3\.4567|-2\.4567|1796\.5433|2,400|\+75 bps|\+9 USDT/)
  return {
    incomeValues:await incomeSection.locator('.income-values').first().locator('strong').allTextContents(),
    costColumns:0,
    costMessage:await costSection.getByText('交易成本待核对',{exact:true}).innerText(),
  }
}

async function createPage(browser,width){
  const page=await browser.newPage({viewport:{width,height:940}})
  page.setDefaultTimeout(7000)
  const errors=[]
  page.on('pageerror',error=>errors.push('pageerror '+error.message))
  page.on('websocket',socket=>{
    const address=new URL(socket.url())
    const expected=new URL(url)
    if(address.host!==expected.host){
      errors.push('external WEBSOCKET '+socket.url())
      try{socket.close()}catch{}
    }
  })
  await page.route('**/*',route=>{
    const request=route.request()
    const address=new URL(request.url())
    if(!['http:','https:'].includes(address.protocol))return route.continue()
    if(request.url()===url+'/api/crypto/watchlist/migrate'&&request.method()==='POST')return route.fulfill({json:[]})
    if(address.origin!==url){
      errors.push(`external ${request.method()} ${request.url()}`)
      return route.abort()
    }
    const researchJobWrite=request.method()==='POST'&&(
      address.pathname==='/api/quant/research/jobs'
      ||/^\/api\/quant\/research\/jobs\/[^/]+\/cancel$/.test(address.pathname))
    if(address.pathname.includes('/research/unified')
      ||address.pathname.includes('/research/accounts')
      ||(request.method()!=='GET'&&!researchJobWrite)){
      errors.push(`${request.method()} ${request.url()}`)
      return route.abort()
    }
    return route.continue()
  })
  return {page,errors}
}

let browser
try{
  browser=await chromium.launch(process.env.PLAYWRIGHT_EXECUTABLE_PATH
    ? {executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH}
    : {})
  const browserVersion=browser.version()
  for(const width of [1440,390]){
    const {page,errors}=await createPage(browser,width)
    const screenshots=[]
    const record={
      viewport:{width,height:940},
      scenario:'complete-demo->real-isolation->environment-mismatch->recovery->arithmetic-error->recovery->guest',
      amounts:{frozen:EXPECTED},
      tradeCost:{},
      capitalEfficiency:{},
      browserVersion,
      errors,
      screenshots,
    }
    const check=async name=>{
      await page.waitForTimeout(120)
      const filename=`${name}-${width}.png`
      await page.screenshot({path:resolve(out,filename)})
      screenshots.push(`output/playwright/v12-modules/${filename}`)
      assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth-innerWidth),0,name)
      assert.deepEqual(errors,[],name)
    }
    try{
      errorMode='complete'
      operator=true
      requests.length=0
      await page.goto(url)
      await page.getByText(/参考上限 100 USDT/).waitFor()
      await page.locator('.account-desk .brief strong').filter({hasText:'+12.3456'}).waitFor()
      assert.equal(await page.locator('.desk-tabs [aria-current]').innerText(),'OKX 模拟盘')
      assert.ok(!requests.some(request=>request.includes('/real/')))
      const nav=page.getByRole('navigation',{name:'主导航'})
      assert.deepEqual(await nav.locator('a').allTextContents(),['交易工作台','量化研究','自动交易','收益分析','系统管理'])
      const click=name=>nav.getByRole('link',{name,exact:true}).click()
      await page.getByRole('button',{name:'15分钟'}).click()
      await page.locator('.chart svg').first().waitFor()
      await page.locator('.desk-tabs').getByText('OKX 模拟盘').click()
      await page.getByText(/当前持仓 1/).waitFor()
      await check('desk')

      requests.length=0
      await click('收益分析')
      await page.locator('.quant-income').waitFor()
      record.amounts.demo=await assertIncome(page.locator('.quant-income'),'DEMO',width)
      record.attribution={}
      record.attribution.demo=await assertAttribution(page.locator('.quant-income'),'DEMO',width)
      await page.locator('.trade-costs .cost-columns').waitFor()
      record.tradeCost.demo=await assertTradeCost(page.locator('.trade-costs'),'DEMO',width)
      record.equityHistory={}
      record.equityHistory.demo=await assertEquityHistory(page.locator('.account-desk'),'DEMO',width)
      record.capitalEfficiency.demo=await assertCapitalEfficiency(page.locator('.account-desk'),'DEMO',width)
      assert.ok(requests.includes('GET /api/quant/live/income'))
      assert.ok(requests.includes('GET /api/quant/live/strategy-income'))
      assert.ok(requests.includes('GET /api/quant/live/income-attribution'))
      assert.ok(requests.includes('GET /api/quant/live/trade-costs'))
      assert.ok(requests.some(request=>request.startsWith('GET /api/quant/live/equity-history')))
      assert.ok(requests.some(request=>request.startsWith('GET /api/quant/live/capital-efficiency')))
      assert.ok(!requests.some(request=>request.includes('/quant/real/')))
      await check('income')

      requests.length=0
      await page.locator('.desk-tabs .cash').click()
      await page.waitForURL(link=>new URL(link).pathname==='/income'&&new URL(link).searchParams.get('env')==='real')
      record.amounts.real=await assertIncome(page.locator('.quant-income'),'REAL',width)
      record.attribution.real=await assertAttribution(page.locator('.quant-income'),'REAL',width)
      await page.locator('.trade-costs .cost-columns').waitFor()
      record.tradeCost.real=await assertTradeCost(page.locator('.trade-costs'),'REAL',width)
      record.equityHistory.real=await assertEquityHistory(page.locator('.account-desk'),'REAL',width)
      record.capitalEfficiency.real=await assertCapitalEfficiency(page.locator('.account-desk'),'REAL',width)
      assert.ok(requests.includes('GET /api/quant/real/overview'))
      assert.ok(requests.includes('GET /api/quant/real/income'))
      assert.ok(requests.includes('GET /api/quant/real/strategy-income'))
      assert.ok(requests.includes('GET /api/quant/real/income-attribution'))
      assert.ok(requests.includes('GET /api/quant/real/trade-costs'))
      assert.ok(requests.some(request=>request.startsWith('GET /api/quant/real/equity-history')))
      assert.ok(requests.some(request=>request.startsWith('GET /api/quant/real/capital-efficiency')))
      assert.ok(!requests.some(request=>request.includes('/quant/live/')))
      const realBody=await page.locator('.account-desk').innerText()
      for(const stale of ['+12.3456','+13.3456','+1,000','+700','+0.4 USDT','-0.1 USDT','-0.05 USDT','-1.05 USDT','PASSIVE_ORDER_PLACEMENT_ONLY']){
        assert.ok(!realBody.includes(stale),`REAL contains DEMO value ${stale}`)
      }
      await page.locator('.trade-costs .selector select').selectOption('0')
      await page.locator('.trade-costs .estimate-values').waitFor()
      await check('income-real')

      record.amounts.errorRecovery={}
      errorMode='environment'
      await clickAccountRefresh(page)
      record.amounts.errorRecovery.environmentMismatch=await assertClearedErrors(page,'environment mismatch')
      await check('income-error')

      errorMode='complete'
      await clickAccountRefresh(page)
      await page.locator('.quant-income .income-values').first().locator('strong').first().filter({hasText:'-3.4567'}).waitFor()
      await page.locator('.trade-costs .cost-columns').waitFor()
      await page.locator('.trade-costs .selector select').waitFor()
      assert.equal(await page.locator('.trade-costs .selector select').inputValue(),'0')
      record.amounts.errorRecovery.environmentRestored=true
      record.capitalEfficiency.environmentRestored=await assertCapitalEfficiency(page.locator('.account-desk'),'REAL',width)

      errorMode='incomplete'
      await clickAccountRefresh(page)
      record.amounts.errorRecovery.incomplete=await assertIncompletePanels(page,'incomplete')
      const incompleteCapital=await page.locator('.quant-capital-efficiency').innerText()
      assert.match(incompleteCapital,/INCOME_SYNC_INCOMPLETE/)
      assert.match(incompleteCapital,/不可计算/)
      record.capitalEfficiency.incomplete={available:false,reason:'INCOME_SYNC_INCOMPLETE'}
      await check('income-incomplete')

      errorMode='complete'
      await clickAccountRefresh(page)
      record.amounts.errorRecovery.incompleteRestored=await assertIncome(page.locator('.quant-income'),'REAL',width)
      await page.locator('.trade-costs .cost-columns').waitFor()
      record.tradeCost.realIncompleteRecovered=await assertTradeCost(page.locator('.trade-costs'),'REAL',width,{selectUnavailable:false})
      record.capitalEfficiency.incompleteRestored=await assertCapitalEfficiency(page.locator('.account-desk'),'REAL',width)

      errorMode='arithmetic'
      await clickAccountRefresh(page)
      record.amounts.errorRecovery.arithmetic=await assertClearedErrors(page,'arithmetic error')

      errorMode='complete'
      await clickAccountRefresh(page)
      record.amounts.errorRecovery.arithmeticRestored=await assertIncome(page.locator('.quant-income'),'REAL',width)
      await page.locator('.trade-costs .cost-columns').waitFor()
      record.tradeCost.realRecovered=await assertTradeCost(page.locator('.trade-costs'),'REAL',width,{selectUnavailable:false})
      record.capitalEfficiency.arithmeticRestored=await assertCapitalEfficiency(page.locator('.account-desk'),'REAL',width)
      await check('income-recovered')

      await click('自动交易')
      await page.locator('.quant-live-page').waitFor()
      assert.equal(new URL(page.url()).pathname,'/quant-strategies')
      await check('trade')
      const tabs=page.getByRole('navigation',{name:'自动交易环境'})
      assert.deepEqual(await tabs.locator('a').allTextContents(),['OKX 模拟盘','OKX 实盘 · 真钱'])
      await tabs.locator('.real-tab').click()
      await page.waitForURL(url+'/quant-real')
      await page.locator('.quant-live-page').waitFor()
      assert.equal(new URL(page.url()).pathname,'/quant-real')
      await page.goto(url+'/shadow?env=real#plan-shadow')
      await page.locator('.quant-live-page').waitFor()
      assert.equal(page.url(),url+'/quant-strategies')
      await click('系统管理')
      await page.getByText('已核验',{exact:true}).waitFor()
      await check('system')
      await click('量化研究')
      await page.getByRole('link',{name:'价格行为研究',exact:true}).click()
      await page.locator('.price-behavior').waitFor()
      assert.match(await page.locator('.price-behavior').innerText(),/价格行为研究/)
      await page.locator('.pb-direction').first().click()
      await page.locator('.pb-table tbody tr').first().waitFor()
      await page.getByRole('button',{name:'查看',exact:true}).first().evaluate(element=>element.click())
      await page.locator('.pb-detail').waitFor()
      const priceDetail=await page.locator('.pb-detail').innerText()
      assert.match(priceDetail,/61 根/)
      assert.match(priceDetail,/输入摘要/)
      await check('price-behavior')
      await page.getByRole('link',{name:'策略竞争',exact:true}).click()
      await page.getByRole('table',{name:'四小时错峰复测'}).waitFor()
      await page.getByRole('button',{name:'价格行为',exact:true}).click()
      await page.getByRole('button',{name:'加入反向费率'}).click()
      assert.match(await page.getByRole('table',{name:'四小时错峰复测'}).innerText(),/-2\.474/)
      assert.equal(await page.getByRole('table',{name:'四市场验证期盈亏归因'}).locator('tbody tr').count(),4)
      await check('research')
      await page.getByRole('link',{name:'前向盈利验证',exact:true}).click()
      await page.locator('section[aria-label="前向盈利验证"]').waitFor()
      await page.locator('section[aria-label="前向盈利验证"] .status.passed').waitFor()
      assert.match(await page.locator('section[aria-label="前向盈利验证"]').innerText(),/49\.00 USDT/)
      assert.ok(requests.includes('GET /api/quant/live/forward-observations'))
      assert.ok(requests.includes('GET /api/quant/live/forward-observations/obs-forward-browser-1'))
      await page.locator('#forward .income-values').getByText('+12.3456').waitFor()
      await page.locator('#forward .desk-tabs .cash').click()
      await page.locator('#forward .income-values').getByText('-3.4567').waitFor()
      assert.equal(await page.getByText('+12.3456').count(),0)
      await page.locator('#forward .trade-costs .cost-columns').waitFor()
      await check('forward')
      if(process.env.V12_FORWARD_ONLY==='1'){
        assert.deepEqual(errors,[])
        results.push(record)
        await writeResults(browserVersion)
        continue
      }
      await page.getByRole('link',{name:'AI 自主研究',exact:true}).click()
      await page.getByText('模拟盘候选',{exact:true}).first().waitFor()
      assert.doesNotMatch(await page.locator('body').innerText(),/影子/)
      await check('ai')
      researchRun={status:'QUEUED',progress:0,finishedAt:null,result:null}
      await page.getByRole('link',{name:'研究任务',exact:true}).click()
      await page.locator('[data-testid="research-jobs-panel"]').waitFor()
      assert.match(await page.locator('[data-testid="research-jobs-panel"]').innerText(),/四市场 4H/)
      await page.locator('[data-testid="research-job-submit"]').click()
      await page.locator('[data-testid="research-job-result"]').waitFor()
      assert.match(await page.locator('[data-testid="research-job-status"]').innerText(),/已完成/)
      assert.match(await page.locator('[data-testid="research-job-progress"]').innerText(),/100%/)
      assert.match(await page.locator('[data-testid="research-job-result"]').innerText(),/trend/)
      assert.match(await page.locator('[data-testid="research-job-stream-state"]').innerText(),/已停止|实时推送|只读轮询/)
      assert.ok(requests.includes('POST /api/quant/research/jobs'))
      record.researchJobs={
        submitted:true,
        status:await page.locator('[data-testid="research-job-status"]').innerText(),
        progress:await page.locator('[data-testid="research-job-progress"]').innerText(),
      }
      await check('research-jobs')
      await page.goto(url+'/system')
      await page.locator('[data-testid="research-service-status"]').waitFor()
      await page.locator('[data-testid="research-service-status"]').getByText('research-0.1.0-fixture',{exact:true}).waitFor()
      const researchStatusText=await page.locator('[data-testid="research-service-status"]').innerText()
      for(const label of ['服务版本','队列长度','最旧等待时长','Worker 心跳','最近成功','周期调度']){
        assert.match(researchStatusText,new RegExp(label),`research system ${label}`)
      }
      assert.match(researchStatusText,/research-0\.1\.0-fixture/)
      record.researchService={version:'research-0.1.0-fixture',healthy:true}
      await check('system-research')
      for(const tab of ['round-five','round-six','round-seven']){
        await page.goto(url+'/quant-research?tab='+tab)
        await page.getByText('下载只读归档 JSON').waitFor()
        assert.doesNotMatch(await page.locator('body').innerText(),/影子/)
      }

      errorMode='complete'
      operator=false
      requests.length=0
      await page.goto(url+'/income?env=real')
      await page.locator('.quant-income .income-values').first().getByText('+12.3456').waitFor()
      await page.locator('.trade-costs .cost-columns').waitFor()
      assert.equal(await nav.locator('a').count(),4)
      assert.equal(await page.locator('.desk-tabs .cash').count(),0)
      assert.ok(requests.includes('GET /api/quant/live/trade-costs'))
      assert.ok(requests.includes('GET /api/quant/live/income-attribution'))
      assert.ok(requests.some(request=>request.startsWith('GET /api/quant/live/capital-efficiency')))
      assert.ok(!requests.some(request=>request.includes('/real/')))
      record.amounts.guest=await assertIncome(page.locator('.quant-income'),'DEMO',width)
      record.attribution.guest=await assertAttribution(page.locator('.quant-income'),'DEMO',width)
      record.tradeCost.guest=await assertTradeCost(page.locator('.trade-costs'),'DEMO',width,{selectUnavailable:false})
      record.capitalEfficiency.guest=await assertCapitalEfficiency(page.locator('.account-desk'),'DEMO',width)
      await check('guest-capital')
      await page.locator('.quant-capital-efficiency .fallback-link').click()
      await page.waitForURL(link=>new URL(link).searchParams.get('capital')==='off')
      assert.equal(await page.locator('.quant-capital-efficiency').count(),0)
      assert.match(await page.locator('.quant-income').innerText(),/已实现净收益/)
      assert.equal(await page.getByText('-3.4567').count(),0)
      await check('guest-income')
      assert.deepEqual(errors,[])
      results.push(record)
      await writeResults(browserVersion)
    }catch(error){
      record.scenario='failed: '+error.message
      errors.push('assertion '+error.message)
      results.push(record)
      await writeResults(browserVersion)
      throw error
    }finally{
      await page.close()
    }
  }
  console.log(process.env.V12_FORWARD_ONLY==='1'
    ? 'V12 29 forward validation desktop/mobile checks passed'
    : 'V12 desktop, mobile, 16A income/cost, 17 equity, 18 calendar, 19 attribution, 20 capital efficiency, 20C research jobs, account isolation and guest checks passed')
}finally{
  await browser?.close()
  app.shutdown(10)
  api.closeAllConnections()
  api.close()
}
