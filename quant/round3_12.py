"""V12 Q23-Q34 offline research runner. No network, account or order access."""
import json
from collections import Counter
from pathlib import Path

from round1_12 import digest, encode, save
from round1_data12 import DEFAULT
from round2_data12 import load_frames
from round3_model12 import (
    ASSETS,
    COST_POLICY,
    COST_SCENARIO_RATES,
    FACTOR_SPECS,
    OFFLINE_POSITION_STATEMENT_EN,
    OFFLINE_POSITION_STATEMENT_ZH,
    PERMISSIONS,
    PORTFOLIO_POLICY,
    ROLE_VARIANTS,
    ROUND3_VERSION,
    build_factor_panel,
    cross_market_study,
    deterministic_decision,
    factor_registry_study,
    funding_factor_study,
    instrument_sizing,
    opportunity_and_gate_study,
    timeframe_ablation,
)
from round3_ops12 import build_ops_report
from unified12 import INITIAL


SCHEMA_VERSION = 'V12.3-round3-4'
OPS_REPORT_AS_OF = '2026-12-16T00:00:00Z'
CODE_FILES = (
    'round3_12.py',
    'round3_model12.py',
    'round3_ops12.py',
    'round2_data12.py',
    'round2_signals12.py',
    'round1_12.py',
    'round1_data12.py',
    'round1_replay12.py',
    'round1_stats12.py',
    'unified12.py',
    'research_forward10.py',
    'research_markets10.py',
    'evidence12.py',
)


def code_hashes():
    return {
        name: digest(Path(__file__).with_name(name).read_bytes())
        for name in CODE_FILES
    }


def audit_view(audit, input_file_sha256=None):
    return {
        'framesSha256': audit['sha256'],
        'framesFileSha256': input_file_sha256,
        'baseSha256': audit['baseSha256'],
        'verifiedFrames': True,
        'source': 'output/v12-local/round2/frames.json',
        'periods': {
            period: {
                'start': item['start'],
                'end': item['end'],
                'count': item['count'],
                'sha256': item['sha256'],
            }
            for period, item in audit['periods'].items()
        },
        'assets': {
            symbol: {
                key: item[key]
                for key in (
                    'instrument', 'state', 'unit', 'lot', 'minimum', 'tick',
                    'minNotional', 'spreadBps', 'zeroVolume15m', 'medianQuote15m',
                    'weekendMedian15m', 'funding', 'eligible', 'permission',
                )
                if key in item
            }
            for symbol, item in audit['assets'].items()
        },
        'limitations': audit['limitations'],
    }


def experiment_identity(audit, input_file_sha256):
    return {
        'schemaVersion': SCHEMA_VERSION,
        'version': ROUND3_VERSION,
        'mode': 'offline',
        'permissions': PERMISSIONS,
        'capitalUsdt': float(INITIAL),
        'input': {
            'source': 'output/v12-local/round2/frames.json',
            'fileSha256': input_file_sha256,
            'framesSha256': audit['sha256'],
            'baseSha256': audit['baseSha256'],
            'periods': {
                period: {
                    'count': item['count'],
                    'sha256': item['sha256'],
                }
                for period, item in audit['periods'].items()
            },
        },
        'code': code_hashes(),
        'policies': {
            'cost': COST_POLICY,
            'portfolio': PORTFOLIO_POLICY,
            'opsReportAsOf': OPS_REPORT_AS_OF,
            'hypothesisIds': [spec['id'] for spec in FACTOR_SPECS],
            'roleVariants': [item[0] for item in ROLE_VARIANTS],
        },
    }


def _opportunity_view(item):
    keys = (
        'rank', 'instance', 'signalId', 'symbol', 'side', 'triggered',
        'current4HSide', 'trainingObservations', 'expectedReturnSignal',
        'expectedGrossBps',
        'expectedNetBps', 'riskAdjustedNetBps', 'expectedNetUsdt',
        'riskAdjustedNetUsdt', 'potentialLossUsdt', 'tailReserveBps',
        'uncertaintyBps', 'spreadCostUsdt', 'reliability', 'liquidity',
        'correlation', 'correlationMaxAbs', 'correlationComparison',
        'marketCorrelationContext', 'holdingHours', 'marginalRiskUsdt', 'score',
        'scoreComponents', 'eligible', 'gatePass', 'reason', 'contracts',
        'notionalUsdt', 'plannedRiskUsdt', 'stopRate', 'roundTripCostRate',
    )
    return {key: item[key] for key in keys}


def _cost_gate_view(item):
    gate = item['gate']
    return {
        'rank': item['rank'],
        'instance': item['instance'],
        'symbol': item['symbol'],
        'side': item['side'],
        'triggered': item['triggered'],
        'pass': gate['pass'],
        'reasons': gate['reasons'],
        'grossReturnBps': gate['grossReturnBps'],
        'componentsBps': gate['componentsBps'],
        'expectedNetBps': gate['expectedNetBps'],
        'riskAdjustedNetBps': gate['riskAdjustedNetBps'],
        'expectedNetUsdt': gate['expectedNetUsdt'],
        'riskAdjustedNetUsdt': gate['riskAdjustedNetUsdt'],
        'uncertaintyBps': gate['uncertaintyBps'],
        'tailReserveBps': gate['tailReserveBps'],
        'capitalOpportunityScenarios': {
            key: {
                'pass': value['pass'],
                'reasons': value['reasons'],
                'expectedNetBps': value['expectedNetBps'],
                'riskAdjustedNetBps': value['riskAdjustedNetBps'],
                'capitalOpportunityBps': (
                    value.get('policy', {}).get('capitalOpportunityBps')
                    if isinstance(value.get('policy'), dict) else None
                ),
            }
            for key, value in item['gateScenarios'].items()
        },
    }


def _deterministic_summary(opportunity, portfolio):
    allocation_map = {}
    for item in portfolio['decisions']:
        allocation_map[item['instance']] = item
    for item in portfolio['rejected']:
        allocation_map[item['instance']] = item
    decisions = []
    for candidate in opportunity['candidates']:
        allocation = allocation_map[candidate['instance']]
        result = deterministic_decision(
            candidate,
            cost_gate=candidate['gate'],
            allocation=allocation,
            observations={'aiAvailable': False, 'aiConfidence': None},
        )
        decisions.append({
            'instance': candidate['instance'],
            'symbol': candidate['symbol'],
            'side': candidate['side'],
            'action': result['action'],
            'approved': result['approved'],
            'reasons': result['reasons'],
        })
    counts = Counter(item['action'] for item in decisions)
    used = portfolio.get('used', {})
    budget_ok = bool(
        used
        and used['grossUsdt'] <= PORTFOLIO_POLICY['grossUsdt'] + 1e-8
        and used['longUsdt'] <= PORTFOLIO_POLICY['longUsdt'] + 1e-8
        and used['shortUsdt'] <= PORTFOLIO_POLICY['shortUsdt'] + 1e-8
        and used['netUsdt'] <= PORTFOLIO_POLICY['netUsdt'] + 1e-8
        and used['riskUsdt'] <= PORTFOLIO_POLICY['totalRiskUsdt'] + 1e-8
        and PORTFOLIO_POLICY['capitalUsdt'] - used['marginUsdt']
        >= PORTFOLIO_POLICY['minimumCashBufferUsdt'] - 1e-8
    )
    return {
        'helper': 'round3_model12.deterministic_decision',
        'aiRequired': False,
        'aiCanOverride': False,
        'failClosed': True,
        'checks': {
            'allowedUniverseOnly': all(
                item['symbol'] in ASSETS for item in opportunity['candidates']
            ),
            'costGateRequired': all(
                item['action'] != 'approve' or candidate['gate']['pass']
                for item, candidate in zip(decisions, opportunity['candidates'])
            ),
            'leverageInvariant': portfolio['leverageCheck']['consistent'],
            'budgetInvariant': budget_ok,
            'duplicateSignalGuard': True,
            'oppositeSideAllowedWithinSharedRisk': True,
            'offlineExecutionIsolation': True,
        },
        'decisionCounts': {
            'approve': counts.get('approve', 0),
            'reduce': counts.get('reduce', 0),
            'reject': counts.get('reject', 0),
        },
        'actualDecision': (
            '离线全部拒绝，不建议新增仓位；当前账户实际持仓未核验'
            if counts.get('approve', 0) + counts.get('reduce', 0) == 0
            else '离线存在研究候选，仍需人工与正式验证；当前账户实际持仓未核验'
        ),
        'accountPositionsVerified': False,
        'offlineRecommendation': 'no_new_positions',
        'statementEn': OFFLINE_POSITION_STATEMENT_EN,
        'decisions': decisions,
    }


def _ops_report_views(ops_report):
    pipeline = ops_report['proposalPipeline']
    separation = ops_report['aiSeparation']
    usage = ops_report['usageLedger']
    usage_summary = usage['emptySummary']
    policy = separation['policy']
    ops_scheduler = ops_report['scheduler']
    ai_research = {
        'source': 'ops.proposalPipeline + ops.aiSeparation',
        'item': 'Q31',
        'status': ops_report['itemSummary']['Q31']['status'],
        'upstreamOpsStatus': ops_report['itemSummary']['Q31']['status'],
        'available': policy['providerConfigured'],
        'proposalPipelineContractPresent': True,
        'proposalPipelineAvailable': False,
        'proposalPipelineAssessment': 'scaffold_contract_only_no_execution_evidence',
        'executionEvidence': False,
        'providerConfigured': policy['providerConfigured'],
        'mode': 'scaffold_contract_only',
        'calls': separation['defaultCalls'],
        'proposals': [],
        'pipeline': {
            'stages': pipeline['stages'],
            'stageCount': pipeline['stageCount'],
            'proposalSchemaVersion': pipeline['proposalSchemaVersion'],
            'resultSchemaVersion': pipeline['resultSchemaVersion'],
            'skippedStagePolicy': pipeline['skippedStagePolicy'],
            'outOfOrderStagePolicy': pipeline['outOfOrderStagePolicy'],
            'failureRecorded': pipeline['failureRecorded'],
            'promotionTarget': pipeline['promotionTarget'],
            'realTradePromotion': pipeline['realTradePromotion'],
            'aiCanExecuteCode': pipeline['aiCanExecuteCode'],
            'aiCanChangeRiskOrPermissions': pipeline['aiCanChangeRiskOrPermissions'],
        },
        'advisoryOnly': separation['advisoryOnly'],
        'advisoryCannotMutateDecision': separation['advisoryCannotMutateDecision'],
        'canExecute': False,
        'canModifyRisk': False,
        'canApproveLive': False,
        'note': (
            '六阶段提案流水线目前仅报告为实现 scaffold 与接口契约。本轮未配置或调用 AI provider，'
            '也未运行任何阶段处理器，因此没有隔离回测、样本外、反方审计或模拟盘执行证据。'
        ),
    }
    ai_cost = {
        'source': 'ops.usageLedger + ops.aiSeparation',
        'schemaVersion': usage['schemaVersion'],
        'currency': usage_summary['currency'],
        'calls': usage_summary['calls'],
        'cacheHits': usage_summary['cacheHits'],
        'idempotencyHits': usage_summary['idempotencyHits'],
        'dailyBudgetUsd': usage_summary['dailyBudgetUsd'],
        'paidBudgetUsd': separation['payBudgetUsd'],
        'spentUsd': usage_summary['spentUsd'],
        'estimatedCostUsd': usage_summary['estimatedCostUsd'],
        'remainingUsd': usage_summary['remainingUsd'],
        'serverCostUsd': usage_summary['serverCostUsd'],
        'totalCostUsd': usage_summary['totalCostUsd'],
        'budgetKnown': usage_summary['budgetKnown'],
        'costKnown': usage_summary['costKnown'],
        'hardDailyCap': usage['hardDailyCap'],
        'unknownCost': usage['unknownCost'],
        'tokens': usage_summary['tokens'],
        'paidBudgetUsdt': separation['payBudgetUsd'],
        'spentUsdt': usage_summary['spentUsd'],
        'remainingBudgetUsdt': usage_summary['remainingUsd'],
        'serverCostUsdt': usage_summary['serverCostUsd'],
        'status': 'offline_zero_call_zero_budget',
        'note': '运营账本默认零调用、零日预算、服务器费用未知。零预算与零支出仅保留兼容别名。',
    }
    scheduler = {
        'source': 'ops.scheduler',
        'item': 'Q34',
        'status': ops_report['itemSummary']['Q34']['status'],
        'available': True,
        'implemented': True,
        'state': 'implemented_offline_not_started',
        'daemonRunning': ops_scheduler['daemonRunning'],
        'serverTouched': ops_report['serverTouched'],
        'thisRunPersistedState': False,
        'lastRunAt': None,
        'nextRunAt': None,
        'cadences': ops_scheduler['cadences'],
        'jobs': ops_scheduler['jobs'],
        'defaultMaxJobs': ops_scheduler['defaultMaxJobs'],
        'defaultComputeBudget': ops_scheduler['defaultComputeBudget'],
        'deterministicTaskIds': ops_scheduler['deterministicTaskIds'],
        'taskIdDeduplication': ops_scheduler['taskIdDeduplication'],
        'missingDataPausesRelatedJobs': ops_scheduler['missingDataPausesRelatedJobs'],
        'recoveryResumes': ops_scheduler['recoveryResumes'],
        'statePath': ops_scheduler['statePath'],
        'exampleStatePath': ops_scheduler['exampleStatePath'],
        'persistence': ops_scheduler['persistence'],
        'stateSchemaVersion': ops_scheduler['stateSchemaVersion'],
        'resultSchemaVersion': ops_scheduler['resultSchemaVersion'],
        'stopDate': ops_scheduler['stopDate'],
        'stopAt': ops_scheduler['stopAt'],
        'taskIdFormat': ops_scheduler['taskIdFormat'],
        'note': '仅引用默认状态路径。本次只构建离线报告，未运行调度器，也未创建或修改调度状态文件。',
    }
    return {
        'ops': ops_report,
        'aiResearch': ai_research,
        'aiCost': ai_cost,
        'scheduler': scheduler,
    }


def study(frames, audit, *, input_file_sha256=None,
          existing_positions=None, holding_hours=12.0):
    sizing = instrument_sizing(frames, audit)
    panel = build_factor_panel(frames)
    funding = funding_factor_study(panel)
    timeframes = timeframe_ablation(frames, panel)
    factors = factor_registry_study(panel)
    cross = cross_market_study(frames, panel)
    opportunity_portfolio = opportunity_and_gate_study(
        frames,
        audit,
        panel,
        sizing,
        existing=existing_positions,
        holding_hours=holding_hours,
    )
    opportunity = opportunity_portfolio['opportunity']
    portfolio = opportunity_portfolio['portfolio']
    deterministic = _deterministic_summary(opportunity, portfolio)
    candidates = opportunity['candidates']
    cost_evaluations = [_cost_gate_view(item) for item in candidates]
    pass_expected = sum(
        item['expectedNetBps'] is not None
        and 'expected_net_not_positive' not in item['reasons']
        for item in cost_evaluations
    )
    pass_risk_adjusted = sum(
        item['riskAdjustedNetBps'] is not None
        and 'risk_adjusted_net_not_positive' not in item['reasons']
        for item in cost_evaluations
    )
    passed_both = sum(item['pass'] for item in cost_evaluations)
    scenario_summary = {}
    for rate in COST_SCENARIO_RATES:
        key = f'{int(round(rate * 100))}%'
        scenarios = [
            item['capitalOpportunityScenarios'][key] for item in cost_evaluations
        ]
        scenario_summary[key] = {
            'annualRate': rate,
            'evaluated': len(scenarios),
            'passedExpectedNet': sum(
                item['expectedNetBps'] is not None
                and 'expected_net_not_positive' not in item['reasons']
                for item in scenarios
            ),
            'passedRiskAdjustedNet': sum(
                item['riskAdjustedNetBps'] is not None
                and 'risk_adjusted_net_not_positive' not in item['reasons']
                for item in scenarios
            ),
            'passedBothGates': sum(item['pass'] for item in scenarios),
            'capitalOpportunityBpsAtHoldingHours': (
                rate * holding_hours / (365.0 * 24.0) * 10000.0
            ),
        }
    best_test_variant = max(timeframes['variants'], key=lambda item: item['test']['netUsdt'])
    ops_report = build_ops_report(as_of=OPS_REPORT_AS_OF)
    ops_views = _ops_report_views(ops_report)
    report = {
        'schemaVersion': SCHEMA_VERSION,
        'version': ROUND3_VERSION,
        'round': 3,
        'mode': 'offline',
        'permissions': PERMISSIONS,
        'promotion': False,
        'data': audit_view(audit, input_file_sha256),
        'accountPositionBoundary': {
            'accountPositionsVerified': False,
            'offlineRecommendation': 'no_new_positions',
            'statementZh': OFFLINE_POSITION_STATEMENT_ZH,
            'statementEn': OFFLINE_POSITION_STATEMENT_EN,
        },
        'economics': {
            'capitalUsdt': float(INITIAL),
            'costModel': {
                'commissionBpsPerSide': COST_POLICY['commissionBpsPerSide'],
                'spreadBpsPerSide': COST_POLICY['spreadBpsPerSide'],
                'slippageBpsPerSide': COST_POLICY['slippageBpsPerSide'],
                'roundTripDirectBps': COST_POLICY['roundTripDirectBps'],
                'failureProbability': COST_POLICY['failureProbability'],
                'failureLossBps': COST_POLICY['failureLossBps'],
                'capitalOpportunityAnnual': COST_POLICY['capitalOpportunityAnnual'],
                'provenance': '研究假设；历史缓存没有逐笔盘口价差，故不将采集时的一档盘口回填历史。',
            },
            'capitalOpportunityAnnualRatesStudied': list(COST_SCENARIO_RATES),
            'capitalOpportunityScenarios': scenario_summary,
            'primaryCapitalOpportunityAnnual': 0.05,
        },
        'q23Sizing': sizing,
        'q24Portfolio': {
            'policy': PORTFOLIO_POLICY,
            'capabilities': {
                'multiProduct': True,
                'sameProductOppositeSides': True,
                'perProductLeverageInvariant': True,
                'sharedGrossLongShortNetRiskBudgets': True,
                'canApproveReduceOrReject': True,
                'explicitTriggeredAndCostGateRequired': True,
                'recomputesAndValidatesPlannedRisk': True,
                'unknownSizingFailsClosed': True,
            },
            'allocationScope': (
                'offline candidate proposals only; current account positions are not verified'
            ),
            'allocationResult': portfolio,
        },
        'q25Opportunity': {
            'formula': opportunity['formula'],
            'holdingHours': opportunity['holdingHours'],
            'existingPositionsProvided': opportunity['existingPositionsProvided'],
            'correlationBasis': opportunity['correlationBasis'],
            'candidates': [_opportunity_view(item) for item in candidates],
            'selected': opportunity['selected'],
            'rankedCount': opportunity['rankedCount'],
            'eligibleCount': opportunity['eligibleCount'],
            'selectedCount': opportunity['selectedCount'],
            'decision': opportunity['decision'],
        },
        'q26Funding': funding,
        'q27Timeframes': timeframes,
        'q28CostGate': {
            'policy': COST_POLICY,
            'capitalOpportunityRates': list(COST_SCENARIO_RATES),
            'capitalOpportunityScenarios': scenario_summary,
            'formula': (
                'expectedNet = gross - 2*commission - 2*spread - 2*slippage '
                '- expectedFundingCost - failureProbability*failureLoss - '
                'capitalOpportunityAnnual*holdingHours/(365*24)*10000; '
                'riskAdjustedNet = expectedNet - 1.645*grossSE - positiveTailReserve'
            ),
            'evaluations': cost_evaluations,
            'summary': {
                'evaluated': len(cost_evaluations),
                'passedBothGates': passed_both,
                'passedExpectedNet': pass_expected,
                'passedRiskAdjustedNet': pass_risk_adjusted,
                'decision': (
                    '全部候选未同时通过成本后净期望和风险调整门槛，拒绝交易。'
                    if passed_both == 0 else '仅研究通过双门槛的候选，需其他检查，不自动晋级。'
                ),
            },
        },
        'q29Factors': factors,
        'q30CrossMarket': cross,
        'q32Deterministic': deterministic,
        **ops_views,
        'summary': {
            'decision': OFFLINE_POSITION_STATEMENT_ZH,
            'statementEn': OFFLINE_POSITION_STATEMENT_EN,
            'accountPositionsVerified': False,
            'offlineRecommendation': 'no_new_positions',
            'promotion': False,
            'promoted': [],
            'ranked': [
                {
                    'rank': item['rank'],
                    'symbol': item['symbol'],
                    'side': item['side'],
                    'score': item['score'],
                    'eligible': item['eligible'],
                    'reason': item['reason'],
                }
                for item in candidates
            ],
            'costGatePassed': sum(item['gatePass'] for item in candidates),
            'opportunityEligible': opportunity['eligibleCount'],
            'deterministicDecision': deterministic['actualDecision'],
            'fundingSupported': funding['summary'],
            'factorGrades': factors['gradeCounts'],
            'factorMissingData': factors['missingData'],
            'bestTimeframeVariantOnTest': {
                'key': best_test_variant['key'],
                'name': best_test_variant['name'],
                'trainNetUsdt': best_test_variant['train']['netUsdt'],
                'testNetUsdt': best_test_variant['test']['netUsdt'],
                'trainTrades': best_test_variant['train']['trades'],
                'testTrades': best_test_variant['test']['trades'],
                'stillNegative': best_test_variant['test']['netUsdt'] <= 0,
                'positiveInBothPeriods': (
                    best_test_variant['train']['netUsdt'] > 0
                    and best_test_variant['test']['netUsdt'] > 0
                ),
            },
            'crossMarketUnavailable': [item['id'] for item in cross['unavailable']],
            'ops': {
                'schemaVersion': ops_report['schemaVersion'],
                'items': ops_report['items'],
                'proposalPipelineStages': ops_report['proposalPipeline']['stageCount'],
                'aiPipelineAssessment': 'scaffold_contract_only_no_execution_evidence',
                'aiPipelineExecutionEvidence': False,
                'promotionTarget': ops_report['proposalPipeline']['promotionTarget'],
                'aiCalls': ops_report['usageLedger']['emptySummary']['calls'],
                'aiPaidBudgetUsd': ops_report['aiSeparation']['payBudgetUsd'],
                'serverCostUsd': ops_report['usageLedger']['emptySummary']['serverCostUsd'],
                'schedulerCadences': ops_report['scheduler']['cadences'],
                'schedulerJobCount': len(ops_report['scheduler']['jobs']),
                'daemonRunning': ops_report['daemonRunning'],
                'serverTouched': ops_report['serverTouched'],
            },
        },
        'limitations': [
            '仅使用已核验本地 frames.json；样本覆盖约 91 天，训练/内部验证并非独立终测。',
            '历史回放假设单边佣金 5 bp、半价差 4 bp、滑点 5 bp，总直接往返成本 28 bp；未重建历史盘口深度、排队、部分成交或强平。',
            '合约面值、步长、最小量和盘口快照为采集时数据，不能证明整个回测区间规则从未变化。',
            '7 日与 28 日资金费使用已结算值；组合结果均为研究诊断，不能相加为真实账户收益。',
            'Q30 使用 OKX USDT 永续样本，不等同于 QQQ/SPY 现货 ETF 成交；宏观事件与休市现货偏离因数据缺失标记 X。',
            'Q29 因子相关只使用训练段，Holm 校正在每个样本段覆盖 12 个固定假设；Q30 美股常规时段按 09:30–16:00 美东规则与夏令时处理，缺少权威节假日表，规则推导的假日从统计中标记为缺失。',
            'Q31 六阶段提案流水线仅作为本地 scaffold/contract 报告，本轮没有运行任何 AI 或下游阶段处理器，不能视为策略执行证据；默认零调用、零预算、服务器费用未知。',
            'Q33/Q34 为本地离线运营实现与报告片段，本次未运行守护进程或一次性任务，未创建或修改默认调度状态文件；零订单、零实盘权限、零晋级。',
        ],
    }
    return report


def publish(folder=DEFAULT, frames_path=None):
    folder = Path(folder)
    path = Path(frames_path) if frames_path is not None else folder / 'round2' / 'frames.json'
    input_file_sha256 = digest(path.read_bytes())
    frames, audit = load_frames(path)
    if digest(path.read_bytes()) != input_file_sha256:
        raise ValueError('input changed during load')
    identity = experiment_identity(audit, input_file_sha256)
    uid = digest(encode(identity))
    run = folder / 'round3' / 'runs' / uid
    seal = run / 'manifest.json'
    report_path = run / 'report.json'
    if seal.exists():
        record = json.loads(seal.read_bytes())
        if record.get('identity') != identity or record.get('id') != uid:
            raise ValueError('experiment identity mismatch')
        if record.get('input', {}).get('sha256') != audit['sha256']:
            raise ValueError('input mismatch')
        if record.get('input', {}).get('fileSha256') != input_file_sha256:
            raise ValueError('input file hash mismatch')
        if digest(report_path.read_bytes()) != record.get('hashes', {}).get('report.json'):
            raise ValueError('archive mismatch')
        report = json.loads(report_path.read_bytes())
    else:
        report = study(frames, audit, input_file_sha256=input_file_sha256)
        report['id'] = uid
        report['fingerprint'] = uid
        report['manifest'] = f'round3/runs/{uid}/manifest.json'
        if report['mode'] != 'offline' or report['permissions'] != PERMISSIONS:
            raise ValueError('not a read-only offline report')
        if report['promotion'] is not False or report['summary']['promotion'] is not False:
            raise ValueError('promotion must remain false')
        payload = encode(report)
        manifest = {
            'schemaVersion': SCHEMA_VERSION,
            'id': uid,
            'fingerprint': uid,
            'immutable': True,
            'identity': identity,
            'input': {
                'path': 'round2/frames.json',
                'fileSha256': input_file_sha256,
                'sha256': audit['sha256'],
                'baseSha256': audit['baseSha256'],
            },
            'hashes': {'report.json': digest(payload)},
            'permissions': PERMISSIONS,
            'promotion': False,
        }
        save(report_path, payload)
        save(seal, encode(manifest))
    if report.get('id') != uid or report.get('fingerprint') != uid:
        raise ValueError('report identity mismatch')
    if (report.get('mode') != 'offline'
            or report.get('permissions') != PERMISSIONS
            or report.get('promotion') is not False
            or report.get('summary', {}).get('promotion') is not False):
        raise ValueError('not an offline non-promoting report')
    payload = encode(report)
    save(folder / 'round-three.json', payload)
    return report


def main():
    report = publish()
    print(report['id'], report['summary']['decision'], report['summary']['factorGrades'])
    print('costGatePassed', report['summary']['costGatePassed'],
          'opportunityEligible', report['summary']['opportunityEligible'])
    print('bestTest', report['summary']['bestTimeframeVariantOnTest']['key'],
          report['summary']['bestTimeframeVariantOnTest']['testNetUsdt'])


if __name__ == '__main__':
    main()
