"""V12 Q23-Q32 deterministic research model. Offline only."""
import datetime as dt
import math
import statistics
from functools import lru_cache
from collections import Counter, defaultdict
from itertools import combinations
from math import fsum, isclose

from round2_signals12 import STEPS, corr, snapshot, state
from unified12 import ASSETS, DAY, HOUR, INITIAL, STEP


ROUND3_VERSION = 'V12.3'
PERMISSIONS = {'live': False, 'orders': False, 'aiOverride': False}
COST_SCENARIO_RATES = (0.0, 0.03, 0.05, 0.08)
OFFLINE_POSITION_STATEMENT_ZH = '离线研究不建议新增仓位；当前账户实际持仓未核验。'
OFFLINE_POSITION_STATEMENT_EN = (
    'offline does not recommend new positions; current account positions not verified'
)

COST_POLICY = {
    'commissionBpsPerSide': 5.0,
    'spreadBpsPerSide': 4.0,
    'slippageBpsPerSide': 5.0,
    'failureProbability': 0.005,
    'failureLossBps': 20.0,
    'capitalOpportunityAnnual': 0.05,
    'minimumPassingNetBps': 0.0,
}
COST_POLICY['roundTripDirectBps'] = 2.0 * (
    COST_POLICY['commissionBpsPerSide']
    + COST_POLICY['spreadBpsPerSide']
    + COST_POLICY['slippageBpsPerSide']
)
COST_POLICY['perSideDirectRate'] = COST_POLICY['roundTripDirectBps'] / 20000.0
COST_POLICY['roundTripDirectRate'] = COST_POLICY['roundTripDirectBps'] / 10000.0

PORTFOLIO_POLICY = {
    'capitalUsdt': float(INITIAL),
    'grossUsdt': 140.0,
    'longUsdt': 90.0,
    'shortUsdt': 90.0,
    'netUsdt': 70.0,
    'totalRiskUsdt': 4.0,
    'productRiskUsdt': 2.0,
    'correlatedRiskUsdt': 2.0,
    'minimumCashBufferUsdt': 60.0,
    'maxLeverage': 1.0,
}

CORRELATION_GROUPS = (('QQQ', 'SPY'),)
FACTOR_HORIZONS = (1, 2, 3, 6, 12)

FACTOR_SPECS = (
    {
        'id': 'trend_momentum',
        'name': '4H 时间序列动量',
        'category': 'price',
        'formula': 'f_t = close_t / close_{t-20} - 1',
        'mechanism': '趋势延续与信息扩散。',
        'source': 'Moskowitz, Ooi & Pedersen, Time Series Momentum, AQR / JFE 2012；本项目短窗独立实现。',
        'applicability': list(ASSETS),
        'requiredData': ['closed 4H OHLCV'],
    },
    {
        'id': 'price_action',
        'name': '4H 支撑阻力与价格行为',
        'category': 'price_action',
        'formula': 'f_t = side_t * |close_t - trigger_t| / ATR14_t，无有效形态时为 0',
        'mechanism': '支撑收回、阻力回落及突破延续后的短线惯性。',
        'source': 'CoinScope quant/round2_signals12.py 的固定 price_plan 规则。',
        'applicability': list(ASSETS),
        'requiredData': ['closed 4H OHLCV', 'prior 20-bar channel'],
    },
    {
        'id': 'short_term_reversal',
        'name': '短期反转',
        'category': 'statistical',
        'formula': 'f_t = -(close_t / close_{t-1} - 1)',
        'mechanism': '单根 4H 过度反应后的均值回归候选机制。',
        'source': 'Jegadeesh (1990), Evidence of Predictable Behavior of Security Returns。',
        'applicability': list(ASSETS),
        'requiredData': ['closed 4H OHLCV'],
    },
    {
        'id': 'funding_7d',
        'name': '7 日资金费拥挤因子',
        'category': 'funding',
        'formula': 'f_t = -sum(realizedFundingRate, [t-7d, t))',
        'mechanism': '正资金费反映多头拥挤，反向参与并获取资金费；负值相反。',
        'source': 'OKX public funding-rate-history；Q17/Q26 固定 7 日基准。',
        'applicability': list(ASSETS),
        'requiredData': ['7d complete 8h funding settlements'],
    },
    {
        'id': 'funding_28d',
        'name': '28 日资金费对照因子',
        'category': 'funding',
        'formula': 'f_t = -sum(realizedFundingRate, [t-28d, t))',
        'mechanism': '较长窗口的资金费拥挤与持有收益对照。',
        'source': 'OKX public funding-rate-history；Q17/Q26 固定 28 日对照。',
        'applicability': list(ASSETS),
        'requiredData': ['28d complete 8h funding settlements'],
    },
    {
        'id': 'open_interest',
        'name': '持仓量变化',
        'category': 'derivatives',
        'formula': 'f_t = ΔOI_t / OI_{t-k}',
        'mechanism': '新增杠杆与趋势确认或拥挤反转。',
        'source': 'OKX derivatives data；当前本地 frames.json 未包含 OI 序列。',
        'applicability': list(ASSETS),
        'requiredData': ['historical open interest by instrument'],
        'missingReason': '本地已核验 frames.json 仅含 OHLCV 与资金费，无 OI 历史。',
    },
    {
        'id': 'spot_perp_basis',
        'name': '现货永续基差',
        'category': 'derivatives',
        'formula': 'f_t = -(perp_t / spot_t - 1)',
        'mechanism': '基差高估时的收敛收益与杠杆拥挤。',
        'source': 'OKX spot and swap data；当前本地 frames.json 未包含 spot 序列。',
        'applicability': list(ASSETS),
        'requiredData': ['synchronized spot and perpetual closes'],
        'missingReason': '本地已核验 frames.json 仅含 USDT 永续行情，不能构造同步基差。',
    },
    {
        'id': 'taker_imbalance',
        'name': '主动买卖失衡',
        'category': 'microstructure',
        'formula': 'f_t = (takerBuyVolume_t - takerSellVolume_t) / (takerBuyVolume_t + takerSellVolume_t)',
        'mechanism': '主动成交方向与短期供需压力。',
        'source': 'OKX trade/candle taker-volume fields；当前缓存未保留买卖拆分。',
        'applicability': list(ASSETS),
        'requiredData': ['taker buy and sell volume'],
        'missingReason': '已核验 K 线缓存没有主动买量和主动卖量拆分。',
    },
    {
        'id': 'cross_market_strength',
        'name': '跨市场相对强弱',
        'category': 'cross_market',
        'formula': 'f_t = R_{t-6,t}(symbol) - mean_s R_{t-6,t}(s)',
        'mechanism': '四市场横截面相对强弱延续。',
        'source': 'Moskowitz & Grinblatt (1999), Do Industries Explain Momentum?；CoinScope 四产品实现。',
        'applicability': list(ASSETS),
        'requiredData': ['aligned 4H closes for BTC, XAU, QQQ, SPY'],
    },
    {
        'id': 'us_session_effect',
        'name': '美股常规时段动量',
        'category': 'session',
        'formula': (
            'f_t = barReturn_t 若 [t,t+4h] 与美东常规时段工作日 09:30-16:00 重叠，'
            '非时段为 0，已知美股假日重叠则记为缺失'
        ),
        'mechanism': '美股常规交易时段信息到达后的跨时段动量与波动集中。',
        'source': 'French & Roll (1986), Stock return variances: The arrival of information；美东夏令时规则程序化实现。',
        'applicability': list(ASSETS),
        'requiredData': [
            'closed 4H OHLC',
            'US Eastern regular-session clock',
            'authoritative US exchange holiday calendar',
        ],
    },
    {
        'id': 'macro_event_risk',
        'name': '宏观事件共同风险',
        'category': 'event',
        'formula': 'f_t = 事件前后收益冲击与四市场共振',
        'mechanism': 'CPI、非农和美联储决议引发的跨资产共同风险重定价。',
        'source': 'BLS / BEA / Federal Reserve release calendars；当前缓存无事件表。',
        'applicability': list(ASSETS),
        'requiredData': ['timestamped CPI, NFP and FOMC calendars'],
        'missingReason': '本地 frames.json 不含宏观事件时间表或宏观预期/实际值。',
    },
    {
        'id': 'weekend_spot_deviation',
        'name': '美股休市现货偏离',
        'category': 'event',
        'formula': 'f_t = perp_close_t / spot_close_t - 1 在美股休市窗口',
        'mechanism': '股票现货休市而永续交易时，价格发现与现货锚的偏离。',
        'source': 'Synchronized equity spot and 24/7 perpetual market data；当前缓存未包含现货。',
        'applicability': ['QQQ', 'SPY'],
        'requiredData': ['synchronized QQQ/SPY spot and perpetual prices'],
        'missingReason': '本地缓存只有 24/7 USDT 永续，无法计算休市现货偏离。',
    },
)


def _finite(*values):
    return all(isinstance(value, (int, float)) and math.isfinite(value) for value in values)


def _sign(value):
    return int(value > 0) - int(value < 0)


def _mean(values):
    values = list(values)
    return fsum(values) / len(values) if values else None


def _stdev(values, sample=True):
    values = list(values)
    if len(values) < (2 if sample else 1):
        return None
    value = statistics.stdev(values) if sample else statistics.pstdev(values)
    return value if math.isfinite(value) else None


def _quantile(values, q):
    values = sorted(values)
    if not values:
        return None
    position = (len(values) - 1) * q
    low = math.floor(position)
    high = math.ceil(position)
    if low == high:
        return values[low]
    weight = position - low
    return values[low] * (1.0 - weight) + values[high] * weight


def _ranks(values):
    order = sorted(range(len(values)), key=lambda i: values[i])
    ranks = [0.0] * len(values)
    position = 0
    while position < len(order):
        end = position + 1
        while end < len(order) and values[order[end]] == values[order[position]]:
            end += 1
        rank = (position + end - 1) / 2.0 + 1.0
        for index in order[position:end]:
            ranks[index] = rank
        position = end
    return ranks


def pearson(left, right):
    pairs = [(float(a), float(b)) for a, b in zip(left, right) if _finite(a, b)]
    if len(pairs) < 3:
        return None
    xs, ys = zip(*pairs)
    mx, my = _mean(xs), _mean(ys)
    vx = fsum((x - mx) ** 2 for x in xs)
    vy = fsum((y - my) ** 2 for y in ys)
    if vx <= 1e-16 or vy <= 1e-16:
        return None
    return max(-1.0, min(1.0, fsum((x - mx) * (y - my) for x, y in pairs) / math.sqrt(vx * vy)))


def spearman(left, right):
    pairs = [(float(a), float(b)) for a, b in zip(left, right) if _finite(a, b)]
    if len(pairs) < 3:
        return None
    xs, ys = zip(*pairs)
    if len(set(xs)) < 2 or len(set(ys)) < 2:
        return None
    return pearson(_ranks(xs), _ranks(ys))


def _policy(base, override):
    result = dict(base)
    if override:
        result.update(override)
    return result


def _closed_prefix(bars, at, step, limit=None):
    high = len(bars)
    limit_at = at - step
    low = 0
    upper = high
    while low < upper:
        middle = (low + upper) // 2
        if bars[middle][0] <= limit_at:
            low = middle + 1
        else:
            upper = middle
    high = low
    if limit is not None:
        high = max(0, high - limit)
        return bars[high:low]
    return bars[:high]


def _true_ranges(bars, end=None, lookback=14):
    end = len(bars) if end is None else end
    start = max(1, end - lookback)
    return [
        max(bars[i][2], bars[i - 1][4]) - min(bars[i][3], bars[i - 1][4])
        for i in range(start, end)
    ]


def atr_pct(bars, end=None, lookback=14):
    end = len(bars) if end is None else end
    ranges = _true_ranges(bars, end, lookback)
    if not ranges:
        return None
    close = bars[end - 1][4]
    return fsum(ranges) / len(ranges) / close if close > 0 else None


def _nth_sunday(year, month, n):
    first = dt.date(year, month, 1)
    offset = (6 - first.weekday()) % 7
    return first + dt.timedelta(days=offset + 7 * (n - 1))


def _nth_weekday(year, month, weekday, n):
    first = dt.date(year, month, 1)
    offset = (weekday - first.weekday()) % 7
    return first + dt.timedelta(days=offset + 7 * (n - 1))


def eastern_timestamp(timestamp_ms):
    current = dt.datetime.fromtimestamp(timestamp_ms / 1000.0, tz=dt.timezone.utc)
    year = current.year
    dst_start = dt.datetime.combine(_nth_sunday(year, 3, 2), dt.time(7, 0), dt.timezone.utc)
    dst_end = dt.datetime.combine(_nth_sunday(year, 11, 1), dt.time(6, 0), dt.timezone.utc)
    offset = dt.timedelta(hours=-4 if dst_start <= current < dst_end else -5)
    return current.astimezone(dt.timezone(offset))


def _easter_sunday(year):
    a = year % 19
    b = year // 100
    c = year % 100
    d = b // 4
    e = b % 4
    f = (b + 8) // 25
    g = (b - f + 1) // 3
    h = (19 * a + b - d - g + 15) % 30
    i = c // 4
    k = c % 4
    offset = (32 + 2 * e + 2 * i - h - k) % 7
    correction = (a + 11 * h + 22 * offset) // 451
    month = (h + offset - 7 * correction + 114) // 31
    day = (h + offset - 7 * correction + 114) % 31 + 1
    return dt.date(year, month, day)


def _observed_fixed_holiday(day):
    if day.weekday() == 5:
        return day - dt.timedelta(days=1)
    if day.weekday() == 6:
        return day + dt.timedelta(days=1)
    return day


@lru_cache(maxsize=16)
def us_equity_holidays(year):
    holidays = {
        _nth_weekday(year, 1, 0, 3),
        _nth_weekday(year, 2, 0, 3),
        _easter_sunday(year) - dt.timedelta(days=2),
        _observed_fixed_holiday(dt.date(year, 6, 19)),
        _observed_fixed_holiday(dt.date(year, 7, 4)),
        _nth_weekday(year, 9, 0, 1),
        _nth_weekday(year, 11, 3, 4),
        _observed_fixed_holiday(dt.date(year, 12, 25)),
    }
    new_year = dt.date(year, 1, 1)
    if new_year.weekday() == 6:
        holidays.add(new_year + dt.timedelta(days=1))
    may_last = dt.date(year, 5, 31)
    holidays.add(may_last - dt.timedelta(days=(may_last.weekday() - 0) % 7))
    return frozenset(holidays)


def _us_session_bucket(timestamp_ms, start_minute=9 * 60 + 30, end_minute=16 * 60):
    local = eastern_timestamp(timestamp_ms)
    if local.weekday() >= 5:
        return 'closed'
    if local.date() in us_equity_holidays(local.year):
        return 'holiday_missing'
    minute = local.hour * 60 + local.minute
    return 'open' if start_minute <= minute < end_minute else 'closed'


def _us_session_overlap_status(start_ms, end_ms, start_minute=9 * 60 + 30,
                               end_minute=16 * 60):
    start = eastern_timestamp(start_ms)
    end = eastern_timestamp(end_ms)
    holiday_overlap = False
    for day_offset in (0, 1):
        day = start.date() + dt.timedelta(days=day_offset)
        if day.weekday() >= 5:
            continue
        zone = eastern_timestamp(
            int(dt.datetime.combine(day, dt.time(12, 0), tzinfo=dt.timezone.utc).timestamp() * 1000)
        ).tzinfo
        window_start = dt.datetime.combine(day, dt.time(0, 0), zone) + dt.timedelta(minutes=start_minute)
        window_end = dt.datetime.combine(day, dt.time(0, 0), zone) + dt.timedelta(minutes=end_minute)
        if start < window_end and end > window_start:
            if day in us_equity_holidays(day.year):
                holiday_overlap = True
            else:
                return 'open'
    return 'holiday_missing' if holiday_overlap else 'closed'


def us_open_overlap(start_ms, end_ms, start_minute=9 * 60 + 30, end_minute=16 * 60):
    return _us_session_overlap_status(start_ms, end_ms, start_minute, end_minute) == 'open'


def _in_us_open_window(timestamp_ms, start_minute=9 * 60 + 30, end_minute=16 * 60):
    return _us_session_bucket(timestamp_ms, start_minute, end_minute) == 'open'


def _beijing_date_index(timestamp_ms):
    return (timestamp_ms + 8 * HOUR) // DAY


def _beijing_weekday_from_index(timestamp_ms):
    return (_beijing_date_index(timestamp_ms) + 3) % 7


def _round_contracts(value, lot):
    if lot <= 0:
        raise ValueError('lot must be positive')
    return math.floor(value / lot + 1e-12) * lot


def size_contract(price, stop_rate, risk_usdt, unit, lot, minimum, *, capital=INITIAL,
                  gross_cap=None, cost_rate=None):
    if not _finite(price, stop_rate, risk_usdt, unit, lot, minimum) or min(
            price, risk_usdt, unit, lot, minimum) <= 0 or stop_rate < 0:
        raise ValueError('invalid sizing inputs')
    cost_rate = COST_POLICY['roundTripDirectRate'] if cost_rate is None else cost_rate
    gross_cap = capital if gross_cap is None else gross_cap
    requested_notional = risk_usdt / max(1e-12, stop_rate + cost_rate)
    capped_notional = min(requested_notional, gross_cap)
    unit_value = price * unit
    raw_contracts = capped_notional / unit_value
    contracts = _round_contracts(raw_contracts, lot)
    notional = contracts * unit_value
    planned_risk = notional * (stop_rate + cost_rate)
    feasible = contracts + 1e-12 >= minimum and notional <= gross_cap + 1e-9 and planned_risk <= risk_usdt + 1e-9
    reason = ''
    if contracts + 1e-12 < minimum:
        reason = 'below_minimum_order'
    elif notional > gross_cap + 1e-9:
        reason = 'gross_cap_exceeded'
    elif planned_risk > risk_usdt + 1e-9:
        reason = 'risk_budget_exceeded'
    minimum_notional = minimum * unit_value
    minimum_risk = minimum_notional * (stop_rate + cost_rate)
    return {
        'price': price,
        'stopRate': stop_rate,
        'roundTripCostRate': cost_rate,
        'riskBudgetUsdt': risk_usdt,
        'requestedNotionalUsdt': requested_notional,
        'cappedNotionalUsdt': capped_notional,
        'rawContracts': raw_contracts,
        'contracts': contracts,
        'unit': unit,
        'lot': lot,
        'minimum': minimum,
        'unitValueUsdt': unit_value,
        'lotValueUsdt': unit_value * lot,
        'minimumNotionalUsdt': minimum_notional,
        'minimumRiskUsdt': minimum_risk,
        'notionalUsdt': notional,
        'plannedRiskUsdt': planned_risk,
        'roundingWasteUsdt': max(0.0, risk_usdt - planned_risk),
        'feasible': feasible,
        'reason': reason,
    }


def instrument_sizing(frames, audit, capital=INITIAL, policy=None, risk_budgets=(0.5, 1.0, 2.0)):
    policy = _policy(PORTFOLIO_POLICY, policy)
    data = frames['4H']
    rows = []
    for symbol in ASSETS:
        asset = data['assets'][symbol]
        price = asset['bars'][-1][4]
        volatility = atr_pct(asset['bars'])
        stop_rate = max(0.005, 1.5 * volatility)
        scenarios = []
        for risk in risk_budgets:
            sized = size_contract(
                price, stop_rate, risk, asset['unit'], asset['lot'], asset['minimum'],
                capital=capital, gross_cap=policy['grossUsdt']
            )
            scenarios.append({
                'riskBudgetUsdt': risk,
                'contracts': sized['contracts'],
                'notionalUsdt': sized['notionalUsdt'],
                'plannedRiskUsdt': sized['plannedRiskUsdt'],
                'roundingWasteUsdt': sized['roundingWasteUsdt'],
                'feasible': sized['feasible'],
                'reason': sized['reason'],
            })
        base = size_contract(
            price, stop_rate, 1.0, asset['unit'], asset['lot'], asset['minimum'],
            capital=capital, gross_cap=policy['grossUsdt']
        )
        info = audit['assets'][symbol]
        rows.append({
            'symbol': symbol,
            'instrument': info['instrument'],
            'priceAtEnd': price,
            'atrPct14': volatility,
            'stopRate': stop_rate,
            'roundTripCostRate': COST_POLICY['roundTripDirectRate'],
            'contractUnit': asset['unit'],
            'lot': asset['lot'],
            'minimum': asset['minimum'],
            'tick': info['tick'],
            'minimumNotionalUsdt': base['minimumNotionalUsdt'],
            'lotNotionalUsdt': base['lotValueUsdt'],
            'minimumRiskAtStopUsdt': base['minimumRiskUsdt'],
            'baseRiskBudgetUsdt': 1.0,
            'contracts': base['contracts'],
            'notionalUsdt': base['notionalUsdt'],
            'plannedRiskUsdt': base['plannedRiskUsdt'],
            'roundingWasteUsdt': base['roundingWasteUsdt'],
            'capitalShare': base['notionalUsdt'] / capital,
            'feasible': base['feasible'],
            'reason': base['reason'],
            'riskScenarios': scenarios,
        })
    return {
        'capitalUsdt': capital,
        'grossCapUsdt': policy['grossUsdt'],
        'riskBudgetsUsdt': list(risk_budgets),
        'formula': 'contracts = floor(min(risk/(stopRate+roundTripCost), grossCap)/(price*contractUnit)/lot)*lot',
        'products': rows,
        'allFeasibleAtBaseRisk': all(row['feasible'] for row in rows),
        'summary': {
            'feasibleProducts': sum(row['feasible'] for row in rows),
            'total': len(rows),
            'smallestMinimumNotionalUsdt': min(row['minimumNotionalUsdt'] for row in rows),
            'largestMinimumNotionalUsdt': max(row['minimumNotionalUsdt'] for row in rows),
        },
    }


def _normalise_request(request, index, default_leverage=1.0):
    result = dict(request)
    result['_index'] = index
    result['instance'] = str(result.get('instance', ''))
    result['symbol'] = str(result.get('symbol', ''))
    raw_side = result.get('side', 0)
    try:
        result['side'] = int(raw_side) if not isinstance(raw_side, bool) and float(raw_side) in (-1.0, 1.0) else 0
    except (TypeError, ValueError):
        result['side'] = 0
    raw_fields_present = {
        field: field in result and result.get(field) is not None and not isinstance(result.get(field), bool)
        for field in ('notionalUsdt', 'plannedRiskUsdt', 'leverage', 'stopRate', 'roundTripCostRate')
    }
    for field, default in (
        ('notionalUsdt', 0.0),
        ('plannedRiskUsdt', math.nan),
        ('leverage', default_leverage),
        ('stopRate', math.nan),
        ('roundTripCostRate', math.nan),
    ):
        raw = result.get(field, default)
        try:
            value = float(raw)
        except (TypeError, ValueError):
            value = math.nan
        result[field] = value if math.isfinite(value) else math.nan
    result['_rawFieldsPresent'] = raw_fields_present
    return result


def _request_validation(request):
    reasons = []
    if not request['instance']:
        reasons.append('missing_instance')
    if request['symbol'] not in ASSETS:
        reasons.append('invalid_symbol')
    if request['side'] not in (-1, 1):
        reasons.append('invalid_side')
    if not _finite(request['notionalUsdt']) or request['notionalUsdt'] <= 0:
        reasons.append('notional_not_positive')
    if not _finite(request['leverage']) or request['leverage'] <= 0:
        reasons.append('leverage_not_positive')
    if not _finite(request['plannedRiskUsdt']) or request['plannedRiskUsdt'] <= 0:
        raw_present = request.get('_rawFieldsPresent', {}).get('plannedRiskUsdt', True)
        reasons.append('planned_risk_missing' if not raw_present else 'planned_risk_not_positive')
    stop_missing = not request.get('_rawFieldsPresent', {}).get('stopRate', True)
    cost_missing = not request.get('_rawFieldsPresent', {}).get('roundTripCostRate', True)
    if stop_missing or cost_missing:
        reasons.append('sizing_data_missing')
    if not stop_missing and (not _finite(request['stopRate']) or request['stopRate'] <= 0):
        reasons.append('stop_rate_not_positive')
    if not cost_missing and (not _finite(request['roundTripCostRate']) or request['roundTripCostRate'] < 0):
        reasons.append('round_trip_cost_rate_invalid')
    computed_risk = None
    if (
        _finite(request['notionalUsdt'], request['stopRate'], request['roundTripCostRate'])
        and request['notionalUsdt'] > 0
        and request['stopRate'] > 0
        and request['roundTripCostRate'] >= 0
    ):
        computed_risk = request['notionalUsdt'] * (
            request['stopRate'] + request['roundTripCostRate']
        )
        if _finite(request['plannedRiskUsdt']) and request['plannedRiskUsdt'] > 0:
            tolerance = max(1e-9, abs(computed_risk) * 1e-6)
            if abs(request['plannedRiskUsdt'] - computed_risk) > tolerance:
                reasons.append('planned_risk_mismatch')
    return sorted(set(reasons)), computed_risk


def _request_valid(request):
    reasons, _ = _request_validation(request)
    return not reasons


def _empty_usage(policy):
    return {
        'grossUsdt': 0.0,
        'longUsdt': 0.0,
        'shortUsdt': 0.0,
        'signedNetUsdt': 0.0,
        'riskUsdt': 0.0,
        'marginUsdt': 0.0,
        'productRiskUsdt': Counter(),
        'groupRiskUsdt': Counter(),
    }


def _usage_add(usage, request, direction=1.0):
    side = request['side']
    notional = request['notionalUsdt'] * direction
    risk = request['plannedRiskUsdt'] * direction
    usage['grossUsdt'] += notional
    if side > 0:
        usage['longUsdt'] += notional
    else:
        usage['shortUsdt'] += notional
    usage['signedNetUsdt'] += side * notional
    usage['riskUsdt'] += risk
    usage['marginUsdt'] += notional / request['leverage']
    usage['productRiskUsdt'][request['symbol']] += risk
    for group in CORRELATION_GROUPS:
        if request['symbol'] in group:
            usage['groupRiskUsdt']['|'.join(group)] += risk


def _remaining(usage, policy):
    return {
        'grossUsdt': policy['grossUsdt'] - usage['grossUsdt'],
        'longUsdt': policy['longUsdt'] - usage['longUsdt'],
        'shortUsdt': policy['shortUsdt'] - usage['shortUsdt'],
        'netAbsUsdt': policy['netUsdt'] - abs(usage['signedNetUsdt']),
        'totalRiskUsdt': policy['totalRiskUsdt'] - usage['riskUsdt'],
        'productRiskBySymbol': {
            symbol: policy['productRiskUsdt'] - usage['productRiskUsdt'][symbol]
            for symbol in ASSETS
        },
        'correlatedRiskByGroup': {
            '|'.join(group): policy['correlatedRiskUsdt'] - usage['groupRiskUsdt']['|'.join(group)]
            for group in CORRELATION_GROUPS
        },
        'cashBufferUsdt': policy['capitalUsdt'] - usage['marginUsdt'],
    }


def _allocation_fit(usage, request, policy):
    notional = request['notionalUsdt']
    risk = request['plannedRiskUsdt']
    side = request['side']
    scale = 1.0
    binding = []
    checks = [
        ('gross', policy['grossUsdt'] - usage['grossUsdt'], notional),
        ('long' if side > 0 else 'short',
         policy['longUsdt' if side > 0 else 'shortUsdt'] - usage['longUsdt' if side > 0 else 'shortUsdt'], notional),
    ]
    for label, headroom, amount in checks:
        if amount > headroom + 1e-12:
            factor = max(0.0, headroom / amount)
            if factor < scale:
                scale = factor
                binding = [label]
            elif isclose(factor, scale):
                binding.append(label)
    signed_after = usage['signedNetUsdt'] + side * notional
    if abs(signed_after) > policy['netUsdt'] + 1e-12:
        if side * notional > 0:
            headroom = policy['netUsdt'] - usage['signedNetUsdt']
        else:
            headroom = policy['netUsdt'] + usage['signedNetUsdt']
        factor = max(0.0, headroom / abs(side * notional))
        if factor < scale:
            scale = factor
            binding = ['net']
        elif isclose(factor, scale):
            binding.append('net')
    risk_checks = [
        ('totalRisk', policy['totalRiskUsdt'] - usage['riskUsdt']),
        ('productRisk', policy['productRiskUsdt'] - usage['productRiskUsdt'][request['symbol']]),
    ]
    for group in CORRELATION_GROUPS:
        if request['symbol'] in group:
            risk_checks.append((
                'correlatedRisk|' + '|'.join(group),
                policy['correlatedRiskUsdt'] - usage['groupRiskUsdt']['|'.join(group)]
            ))
    for label, headroom in risk_checks:
        if risk > headroom + 1e-12:
            factor = max(0.0, headroom / risk) if risk > 0 else 1.0
            if factor < scale:
                scale = factor
                binding = [label]
            elif isclose(factor, scale):
                binding.append(label)
    margin = notional / request['leverage']
    cash_room = policy['capitalUsdt'] - usage['marginUsdt'] - policy['minimumCashBufferUsdt']
    if margin > cash_room + 1e-12:
        factor = max(0.0, cash_room / margin) if margin > 0 else 1.0
        if factor < scale:
            scale = factor
            binding = ['cashBuffer']
        elif isclose(factor, scale):
            binding.append('cashBuffer')
    return max(0.0, min(1.0, scale)), sorted(set(binding))


def _public_request(request):
    result = {}
    for key, value in request.items():
        if key.startswith('_'):
            continue
        result[key] = None if isinstance(value, float) and not math.isfinite(value) else value
    return result


def allocate_portfolio(requests, *, policy=None, existing=None, leverage_by_product=None):
    policy = _policy(PORTFOLIO_POLICY, policy)
    existing = list(existing or [])
    normal_existing = [_normalise_request(item, i) for i, item in enumerate(existing)]
    normal_requests = [
        _normalise_request(item, i + len(normal_existing))
        for i, item in enumerate(requests)
    ]

    leverage_values = defaultdict(set)
    leverage_conflicts = []
    for request in normal_existing + normal_requests:
        if request['symbol'] not in ASSETS:
            continue
        leverage_values[request['symbol']].add(round(request['leverage'], 12))
    for symbol, values in leverage_values.items():
        expected = None if leverage_by_product is None else leverage_by_product.get(symbol)
        if len(values) > 1 or (expected is not None and any(not isclose(v, float(expected)) for v in values)):
            leverage_conflicts.append({
                'symbol': symbol,
                'observed': sorted(values),
                'configured': expected,
                'reason': 'leverage_inconsistent',
            })
    too_high = [
        item for item in normal_existing + normal_requests
        if item['symbol'] in ASSETS and item['leverage'] > policy['maxLeverage'] + 1e-12
    ]
    if leverage_conflicts or too_high:
        reasons = []
        if leverage_conflicts:
            reasons.append('leverage_inconsistent')
        if too_high:
            reasons.append('leverage_above_policy')
        rejected = [
            {
                **_public_request(request),
                'decision': 'rejected',
                'reasons': reasons,
            }
            for request in normal_requests
        ]
        return {
            'status': 'rejected',
            'decisions': [],
            'rejected': rejected,
            'leverageCheck': {
                'automatic': True,
                'consistent': False,
                'conflicts': leverage_conflicts,
                'maxLeverage': policy['maxLeverage'],
            },
            'used': {},
            'remaining': _remaining(_empty_usage(policy), policy),
            'sameProductOppositeSides': [],
        }

    usage = _empty_usage(policy)
    invalid_existing = []
    for request in normal_existing:
        reasons, _ = _request_validation(request)
        if reasons:
            invalid_existing.append({
                'instance': request['instance'],
                'reasons': reasons,
            })
        else:
            _usage_add(usage, request)
    existing_over = any(error > 1e-9 for error in (
        usage['grossUsdt'] - policy['grossUsdt'],
        usage['longUsdt'] - policy['longUsdt'],
        usage['shortUsdt'] - policy['shortUsdt'],
        abs(usage['signedNetUsdt']) - policy['netUsdt'],
        usage['riskUsdt'] - policy['totalRiskUsdt'],
        max(usage['productRiskUsdt'].values(), default=0.0) - policy['productRiskUsdt'],
        max(usage['groupRiskUsdt'].values(), default=0.0) - policy['correlatedRiskUsdt'],
        usage['marginUsdt'] + policy['minimumCashBufferUsdt'] - policy['capitalUsdt'],
    ))
    if invalid_existing or existing_over:
        existing_reasons = ['existing_invalid'] if invalid_existing else ['existing_over_budget']
        return {
            'status': 'rejected',
            'decisions': [],
            'rejected': [
                {
                    **_public_request(request),
                    'decision': 'rejected',
                    'reasons': existing_reasons,
                }
                for request in normal_requests
            ],
            'existingValidation': invalid_existing,
            'leverageCheck': {
                'automatic': True,
                'consistent': True,
                'conflicts': [],
                'maxLeverage': policy['maxLeverage'],
            },
            'used': {},
            'remaining': _remaining(_empty_usage(policy), policy),
            'sameProductOppositeSides': [],
        }

    seen_instances = {request['instance'] for request in normal_existing}
    seen_signal_ids = {
        request.get('signalId') for request in normal_existing
        if request.get('signalId')
    }
    decisions, rejected = [], []
    for request in normal_requests:
        base = _public_request(request)
        reasons, computed_risk = _request_validation(request)
        base['computedPlannedRiskUsdt'] = computed_risk
        if request['instance'] in seen_instances:
            reasons.append('duplicate_instance')
        seen_instances.add(request['instance'])
        signal_id = request.get('signalId')
        if signal_id and signal_id in seen_signal_ids:
            reasons.append('duplicate_signal')
        if signal_id:
            seen_signal_ids.add(signal_id)
        if request.get('triggered') is not True:
            reasons.append('signal_not_triggered' if request.get('triggered') is False else 'triggered_unknown')
        if request.get('costGatePass') is not True:
            reasons.append('cost_gate_failed' if request.get('costGatePass') is False else 'cost_gate_unknown')
        if reasons:
            rejected.append({
                **base,
                'decision': 'rejected',
                'reasons': sorted(set(reasons)),
            })
            continue
        scale, binding = _allocation_fit(usage, request, policy)
        if scale >= 1.0 - 1e-9:
            accepted = dict(request)
            accepted.update(decision='approved', reductionScale=1.0, binding=[])
        elif scale > 0 and request.get('allowScale', False):
            contracts = request.get('contracts')
            lot = request.get('lot')
            minimum = request.get('minimum')
            if not _finite(contracts, lot, minimum) or contracts is None or lot is None or minimum is None:
                rejected.append({
                    **base,
                    'decision': 'rejected',
                    'reasons': ['cannot_quantize_reduction'],
                    'availableScale': scale,
                    'binding': binding,
                })
                continue
            reduced_contracts = _round_contracts(contracts * scale, lot)
            if reduced_contracts + 1e-12 < minimum or reduced_contracts <= 0:
                rejected.append({
                    **base,
                    'decision': 'rejected',
                    'reasons': ['below_minimum_after_reduction'],
                    'availableScale': scale,
                    'binding': binding,
                })
                continue
            ratio = reduced_contracts / contracts
            accepted = dict(request)
            accepted.update(
                contracts=reduced_contracts,
                notionalUsdt=request['notionalUsdt'] * ratio,
                plannedRiskUsdt=request['plannedRiskUsdt'] * ratio,
                decision='reduced',
                reductionScale=ratio,
                binding=binding,
            )
        else:
            rejected.append({
                **base,
                'decision': 'rejected',
                'reasons': ['budget_limit'],
                'availableScale': scale,
                'binding': binding,
            })
            continue
        remaining_sizing_reasons, recomputed = _request_validation(accepted)
        if remaining_sizing_reasons:
            rejected.append({
                **base,
                'decision': 'rejected',
                'reasons': remaining_sizing_reasons,
                'computedPlannedRiskUsdt': recomputed,
            })
            continue
        _usage_add(usage, accepted)
        decisions.append(_public_request(accepted))

    combined = normal_existing + [
        _normalise_request(item, i) for i, item in enumerate(decisions)
    ]
    by_symbol = defaultdict(set)
    for item in combined:
        by_symbol[item['symbol']].add(item['side'])
    opposite = sorted(symbol for symbol, sides in by_symbol.items() if len(sides) == 2)
    return {
        'status': 'ok',
        'decisions': decisions,
        'rejected': rejected,
        'leverageCheck': {
            'automatic': True,
            'consistent': True,
            'conflicts': [],
            'maxLeverage': policy['maxLeverage'],
            'byProduct': {symbol: sorted(values)[0] for symbol, values in leverage_values.items()},
        },
        'used': {
            'grossUsdt': usage['grossUsdt'],
            'longUsdt': usage['longUsdt'],
            'shortUsdt': usage['shortUsdt'],
            'signedNetUsdt': usage['signedNetUsdt'],
            'netUsdt': abs(usage['signedNetUsdt']),
            'riskUsdt': usage['riskUsdt'],
            'marginUsdt': usage['marginUsdt'],
            'productRiskUsdt': dict(usage['productRiskUsdt']),
            'groupRiskUsdt': dict(usage['groupRiskUsdt']),
        },
        'remaining': _remaining(usage, policy),
        'sameProductOppositeSides': opposite,
    }


def score_opportunity(*, expected_net_usdt, potential_loss_usdt, spread_cost_usdt,
                      reliability, liquidity, correlation, holding_hours,
                      marginal_risk_usdt, gate_pass, triggered=True):
    if not _finite(expected_net_usdt, potential_loss_usdt, spread_cost_usdt, reliability,
                   liquidity, holding_hours, marginal_risk_usdt):
        raise ValueError('invalid opportunity metrics')
    correlation_known = correlation is not None and _finite(correlation)
    correlation_value = float(correlation) if correlation_known else 0.0
    reliability = max(0.0, min(1.0, reliability))
    liquidity = max(0.0, min(1.0, liquidity))
    correlation_value = max(-1.0, min(1.0, correlation_value))
    denominator = max(0.01, potential_loss_usdt + marginal_risk_usdt + spread_cost_usdt)
    edge_ratio = expected_net_usdt / denominator
    daily_edge = expected_net_usdt / max(0.25, holding_hours / 24.0)
    spread_ratio = min(1.0, max(0.0, spread_cost_usdt / max(0.01, abs(expected_net_usdt))))
    marginal_ratio = min(1.0, abs(marginal_risk_usdt) / max(0.01, potential_loss_usdt))
    components = {
        'edgeRatio': 50.0 * math.tanh(edge_ratio),
        'dailyEdge': 20.0 * math.tanh(daily_edge),
        'reliability': 20.0 * (2.0 * reliability - 1.0),
        'liquidity': 10.0 * liquidity,
        'correlationPenalty': -10.0 * max(0.0, correlation_value),
        'spreadPenalty': -5.0 * spread_ratio,
        'holdingPenalty': -5.0 * min(1.0, max(0.0, holding_hours) / 48.0),
        'marginalRiskPenalty': -10.0 * marginal_ratio,
    }
    score = fsum(components.values())
    eligible = bool(triggered and gate_pass and correlation_known)
    if not correlation_known:
        reason = '已有仓位相关性数据不足'
    elif not gate_pass:
        reason = '成本后安全净期望未通过'
    elif not triggered:
        reason = '当前无同向 4H 触发'
    else:
        reason = ''
    return {
        'score': score,
        'eligible': eligible,
        'edgeRatio': edge_ratio,
        'components': components,
        'correlationKnown': correlation_known,
        'reason': reason,
    }


def evaluate_cost_gate(gross_return_bps, holding_hours, *, funding_cost_bps=0.0,
                       uncertainty_bps=0.0, tail_reserve_bps=0.0,
                       failure_probability=None, failure_loss_bps=None,
                       notional_usdt=0.0, policy=None):
    policy = _policy(COST_POLICY, policy)
    values = (gross_return_bps, holding_hours, funding_cost_bps, uncertainty_bps,
              tail_reserve_bps, notional_usdt)
    if not _finite(*values) or holding_hours < 0 or notional_usdt < 0:
        raise ValueError('invalid cost gate inputs')
    failure_probability = (
        policy['failureProbability'] if failure_probability is None else failure_probability
    )
    failure_loss_bps = policy['failureLossBps'] if failure_loss_bps is None else failure_loss_bps
    if not _finite(failure_probability, failure_loss_bps) or not 0 <= failure_probability <= 1:
        raise ValueError('invalid failure assumptions')
    commission = 2.0 * policy['commissionBpsPerSide']
    spread = 2.0 * policy['spreadBpsPerSide']
    slippage = 2.0 * policy['slippageBpsPerSide']
    failure = failure_probability * failure_loss_bps
    opportunity = policy['capitalOpportunityAnnual'] * holding_hours / (365.0 * 24.0) * 10000.0
    risk_uncertainty = max(0.0, uncertainty_bps)
    risk_tail = max(0.0, tail_reserve_bps)
    expected_net_bps = (
        gross_return_bps - commission - spread - slippage - funding_cost_bps
        - failure - opportunity
    )
    risk_adjusted_net_bps = expected_net_bps - risk_uncertainty - risk_tail
    reasons = []
    if expected_net_bps <= policy['minimumPassingNetBps']:
        reasons.append('expected_net_not_positive')
    if risk_adjusted_net_bps <= policy['minimumPassingNetBps']:
        reasons.append('risk_adjusted_net_not_positive')
    passed = not reasons
    scale = notional_usdt / 10000.0
    return {
        'pass': passed,
        'reasons': reasons,
        'grossReturnBps': gross_return_bps,
        'componentsBps': {
            'commission': -commission,
            'spread': -spread,
            'slippage': -slippage,
            'funding': -funding_cost_bps,
            'failure': -failure,
            'capitalOpportunity': -opportunity,
            'uncertainty': -risk_uncertainty,
            'tailReserve': -risk_tail,
        },
        'expectedNetBps': expected_net_bps,
        'riskAdjustedNetBps': risk_adjusted_net_bps,
        'expectedNetUsdt': expected_net_bps * scale,
        'riskAdjustedNetUsdt': risk_adjusted_net_bps * scale,
        'uncertaintyBps': risk_uncertainty,
        'tailReserveBps': risk_tail,
        'policy': {
            'commissionBps': commission,
            'spreadBps': spread,
            'slippageBps': slippage,
            'failureExpectedBps': failure,
            'capitalOpportunityBps': opportunity,
            'failureProbability': failure_probability,
            'failureLossBps': failure_loss_bps,
            'capitalOpportunityAnnual': policy['capitalOpportunityAnnual'],
        },
    }


def evaluate_cost_gate_scenarios(gross_return_bps, holding_hours, *, funding_cost_bps=0.0,
                                 uncertainty_bps=0.0, tail_reserve_bps=0.0,
                                 failure_probability=None, failure_loss_bps=None,
                                 notional_usdt=0.0, policy=None,
                                 rates=COST_SCENARIO_RATES):
    base_policy = _policy(COST_POLICY, policy)
    scenarios = {}
    for rate in rates:
        scenario_policy = dict(base_policy)
        scenario_policy['capitalOpportunityAnnual'] = float(rate)
        key = f'{int(round(float(rate) * 100))}%'
        scenarios[key] = evaluate_cost_gate(
            gross_return_bps,
            holding_hours,
            funding_cost_bps=funding_cost_bps,
            uncertainty_bps=uncertainty_bps,
            tail_reserve_bps=tail_reserve_bps,
            failure_probability=failure_probability,
            failure_loss_bps=failure_loss_bps,
            notional_usdt=notional_usdt,
            policy=scenario_policy,
        )
    return scenarios


def deterministic_decision(proposal, *, cost_gate, allocation=None, observations=None):
    del observations
    reasons = []
    if proposal.get('symbol') not in ASSETS:
        reasons.append('symbol_not_allowed')
    if proposal.get('side') not in (-1, 1):
        reasons.append('invalid_side')
    if not cost_gate or cost_gate.get('pass') is not True:
        reasons.append('cost_gate_rejected')
    if not allocation or allocation.get('decision') not in ('approved', 'reduced'):
        reasons.append('portfolio_not_approved')
    try:
        numeric_ok = _finite(
            float(proposal.get('leverage', 1.0)),
            float(proposal.get('plannedRiskUsdt', 0.0)),
        ) and float(proposal.get('plannedRiskUsdt', 0.0)) > 0
    except (TypeError, ValueError):
        numeric_ok = False
    if not numeric_ok:
        reasons.append('invalid_numeric_state')
    if reasons:
        action = 'reject'
    elif allocation['decision'] == 'reduced':
        action = 'reduce'
    else:
        action = 'approve'
    return {
        'action': action,
        'approved': action in ('approve', 'reduce'),
        'reasons': reasons,
        'aiRequired': False,
        'aiOverride': False,
        'failClosed': True,
    }


def _funding_sum(asset, start, end):
    values = [rate for timestamp, rate in asset['funding'] if start < timestamp <= end]
    return fsum(values), len(values)


def _factor_state(asset, i, trailing):
    current = state(asset, i, '4H', trailing)
    bars = asset['bars']
    close = bars[i][4]
    previous = bars[i - 1][4]
    momentum = close / bars[i - 20][4] - 1.0
    ranges = _true_ranges(bars, i + 1, 14)
    atr = fsum(ranges) / len(ranges) if ranges else 0.0
    action_side = current['side']
    trigger = current['trigger']
    action_value = 0.0
    if action_side and trigger is not None and atr > 0:
        action_value = action_side * abs(close - trigger) / atr
    values = {
        'trend_momentum': momentum,
        'price_action': action_value,
        'short_term_reversal': -(close / previous - 1.0),
        'funding_7d': -current['rate7'] if current['rate7'] is not None else None,
        'funding_28d': -current['rate28'] if current['rate28'] is not None else None,
    }
    return current, values


def _opportunity_side(current):
    votes = [
        current['signals']['trend'],
        current['signals']['breakout'],
        current['signals']['action'],
    ]
    return _sign(fsum(votes))


def build_factor_panel(frames):
    data = frames['4H']
    bars_reference = data['assets']['BTC']['bars']
    split = bars_reference[len(bars_reference) // 3 * 2][0]
    rows = []
    for symbol in ASSETS:
        asset = data['assets'][symbol]
        bars = asset['bars']
        for i in range(42, len(bars) - 5):
            if bars[i][0] // STEP % 4:
                continue
            trailing = [
                bars[j][4] / bars[j - 1][4] - 1.0
                for j in range(i - 41, i + 1)
            ]
            current, factor_values = _factor_state(asset, i, trailing)
            if any(factor_values[key] is None for key in ('funding_7d', 'funding_28d')):
                continue
            signal_at = bars[i][0] + STEP
            entry_at = bars[i][0] + 2 * STEP
            exit_at = bars[i][0] + 5 * STEP
            if exit_at < split:
                phase = 'train'
            elif signal_at >= split:
                phase = 'test'
            else:
                continue
            entry_price = bars[i + 2][1]
            exit_price = bars[i + 5][1]
            price_return = exit_price / entry_price - 1.0
            funding_sum, funding_count = _funding_sum(asset, entry_at, exit_at)
            cost_rate = (1.0 + exit_price / entry_price) * COST_POLICY['perSideDirectRate']
            decay_returns = {
                horizon: bars[i + horizon][4] / bars[i][4] - 1.0
                for horizon in FACTOR_HORIZONS
                if i + horizon < len(bars)
            }
            bar_return = bars[i][4] / bars[i][1] - 1.0
            session_status = _us_session_overlap_status(bars[i][0], bars[i][0] + STEP)
            if session_status == 'open':
                session_factor = bar_return
            elif session_status == 'holiday_missing':
                session_factor = None
            else:
                session_factor = 0.0
            rows.append({
                'symbol': symbol,
                'barIndex': i,
                'barAt': bars[i][0],
                'signalAt': signal_at,
                'entryAt': entry_at,
                'exitAt': exit_at,
                'phase': phase,
                'barClose': bars[i][4],
                'entryPrice': entry_price,
                'exitPrice': exit_price,
                'priceReturn': price_return,
                'fundingSum': funding_sum,
                'fundingCount': funding_count,
                'costRate': cost_rate,
                'distance': current['distance'],
                'barMomentum6': bars[i][4] / bars[i - 6][4] - 1.0,
                'usSessionStatus': session_status,
                'trailing': trailing,
                'decayReturns': decay_returns,
                'state': {
                    'opportunitySide': _opportunity_side(current),
                    'trend': current['trend'],
                    'breakout': current['signals']['breakout'],
                    'action': current['signals']['action'],
                    'rate7': current['rate7'],
                    'rate28': current['rate28'],
                    'distance': current['distance'],
                    'momentum': current['momentum'],
                    'extreme': current['extreme'],
                },
                'factors': {
                    'trend_momentum': current['momentum'],
                    'price_action': factor_values['price_action'],
                    'short_term_reversal': factor_values['short_term_reversal'],
                    'funding_7d': factor_values['funding_7d'],
                    'funding_28d': factor_values['funding_28d'],
                    'us_session_effect': session_factor,
                },
            })
    grouped = defaultdict(list)
    for row in rows:
        grouped[row['signalAt']].append(row)
    for group in grouped.values():
        average = fsum(row['barMomentum6'] for row in group) / len(group)
        peer_correlations = {}
        for row in group:
            peer_correlations[row['symbol']] = max(
                (
                    corr(row['trailing'], other['trailing'])
                    for other in group
                    if other['symbol'] != row['symbol']
                ),
                key=abs,
            )
        for row in group:
            row['state']['correlation'] = peer_correlations[row['symbol']]
            del row['trailing']
        for row in group:
            row['factors']['cross_market_strength'] = row['barMomentum6'] - average
    rows.sort(key=lambda row: (row['signalAt'], row['symbol']))
    return {'rows': rows, 'split': split}


def _icing(left, right):
    return {
        'spearman': spearman(left, right),
        'pearson': pearson(left, right),
        'n': sum(1 for a, b in zip(left, right) if _finite(a, b)),
    }


def _betacf(a, b, x):
    qab, qap, qam = a + b, a + 1.0, a - 1.0
    c = 1.0
    d = 1.0 - qab * x / qap
    if abs(d) < 1e-300:
        d = 1e-300
    d = 1.0 / d
    result = d
    for m in range(1, 201):
        m2 = 2 * m
        coefficient = m * (b - m) * x / ((qam + m2) * (a + m2))
        d = 1.0 + coefficient * d
        if abs(d) < 1e-300:
            d = 1e-300
        c = 1.0 + coefficient / c
        if abs(c) < 1e-300:
            c = 1e-300
        d = 1.0 / d
        result *= d * c
        coefficient = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
        d = 1.0 + coefficient * d
        if abs(d) < 1e-300:
            d = 1e-300
        c = 1.0 + coefficient / c
        if abs(c) < 1e-300:
            c = 1e-300
        d = 1.0 / d
        delta = d * c
        result *= delta
        if abs(delta - 1.0) < 3e-14:
            break
    return result


def _regularized_incomplete_beta(a, b, x):
    if x <= 0.0:
        return 0.0
    if x >= 1.0:
        return 1.0
    log_front = (
        math.lgamma(a + b) - math.lgamma(a) - math.lgamma(b)
        + a * math.log(x) + b * math.log1p(-x)
    )
    front = math.exp(log_front)
    if x < (a + 1.0) / (a + b + 2.0):
        return front * _betacf(a, b, x) / a
    return 1.0 - front * _betacf(b, a, 1.0 - x) / b


def spearman_p_value(rho, n):
    """Two-sided Student-t approximation for Spearman correlation."""
    if rho is None or not _finite(rho, n) or n < 4:
        return None
    bounded = max(-0.999999999999, min(0.999999999999, float(rho)))
    degrees = int(n) - 2
    statistic = abs(bounded) * math.sqrt(degrees / max(1e-24, 1.0 - bounded * bounded))
    x = degrees / (degrees + statistic * statistic)
    return max(0.0, min(1.0, _regularized_incomplete_beta(degrees / 2.0, 0.5, x)))


def holm_adjust(pvalues, family_size):
    if family_size < len(pvalues):
        raise ValueError('family size smaller than tested count')
    ordered = sorted(
        (
            (1.0 if value is None else max(0.0, min(1.0, float(value))), index)
            for index, value in enumerate(pvalues)
        ),
        key=lambda item: (item[0], item[1]),
    )
    adjusted = [None] * len(pvalues)
    running = 0.0
    for rank, (pvalue, index) in enumerate(ordered):
        running = max(running, min(1.0, (family_size - rank) * pvalue))
        adjusted[index] = running
    return adjusted


def _phase_rows(rows, phase):
    return [row for row in rows if phase == 'all' or row['phase'] == phase]


def _directional_stats(rows, factor_id, side_rule=None):
    sample = []
    for row in rows:
        factor_value = row['factors'].get(factor_id)
        if not _finite(factor_value):
            continue
        side = _sign(factor_value) if side_rule is None else side_rule(row)
        if not side:
            continue
        price = side * row['priceReturn']
        funding = -side * row['fundingSum']
        gross = price + funding
        cost = row['costRate']
        net = gross - cost
        sample.append({
            'row': row,
            'side': side,
            'price': price,
            'funding': funding,
            'gross': gross,
            'cost': cost,
            'net': net,
        })
    if not sample:
        return {
            'observations': len(rows),
            'trades': 0,
            'priceBps': None,
            'fundingBps': None,
            'grossBps': None,
            'costBps': None,
            'netBps': None,
            'costUsdtAtRisk1': 0.0,
            'netUsdtAtRisk1': 0.0,
            'hitRate': None,
        }
    return {
        'observations': len(rows),
        'trades': len(sample),
        'priceBps': _mean(item['price'] for item in sample) * 10000.0,
        'fundingBps': _mean(item['funding'] for item in sample) * 10000.0,
        'grossBps': _mean(item['gross'] for item in sample) * 10000.0,
        'costBps': _mean(item['cost'] for item in sample) * 10000.0,
        'netBps': _mean(item['net'] for item in sample) * 10000.0,
        'costUsdtAtRisk1': fsum(
            item['cost'] * min(70.0, 1.0 / (item['row']['distance'] + COST_POLICY['roundTripDirectRate']))
            for item in sample
        ),
        'netUsdtAtRisk1': fsum(
            item['net'] * min(70.0, 1.0 / (item['row']['distance'] + COST_POLICY['roundTripDirectRate']))
            for item in sample
        ),
        'hitRate': sum(item['net'] > 0 for item in sample) / len(sample),
    }


def _funding_rule(factor_id):
    return lambda row: _sign(row['factors'][factor_id])


def _trend_rule(row):
    return _sign(row['factors']['trend_momentum'])


def _combined_rule(factor_id):
    return lambda row: _sign(
        _sign(row['factors']['trend_momentum']) + _sign(row['factors'][factor_id])
    )


def funding_factor_study(panel):
    all_rows = panel['rows']
    products = {}
    for symbol in ASSETS:
        symbol_rows = [row for row in all_rows if row['symbol'] == symbol]
        baseline = {
            phase: _directional_stats(_phase_rows(symbol_rows, phase), 'trend_momentum', _trend_rule)
            for phase in ('train', 'test', 'all')
        }
        result = {
            'symbol': symbol,
            'baselinePriceTrend': baseline,
        }
        for lookback, factor_id in ((7, 'funding_7d'), (28, 'funding_28d')):
            standalone = {
                phase: _directional_stats(_phase_rows(symbol_rows, phase), factor_id, _funding_rule(factor_id))
                for phase in ('train', 'test', 'all')
            }
            combined = {
                phase: _directional_stats(_phase_rows(symbol_rows, phase), factor_id, _combined_rule(factor_id))
                for phase in ('train', 'test', 'all')
            }
            incremental = {
                phase: combined[phase]['netUsdtAtRisk1'] - baseline[phase]['netUsdtAtRisk1']
                for phase in ('train', 'test', 'all')
            }
            ic = {}
            for phase in ('train', 'test'):
                selected = _phase_rows(symbol_rows, phase)
                ic[phase] = _icing(
                    [row['factors'][factor_id] for row in selected],
                    [row['priceReturn'] for row in selected],
                )
            supported = (
                incremental['train'] > 0
                and incremental['test'] > 0
                and combined['test']['netUsdtAtRisk1'] > 0
            )
            if supported:
                verdict = '内部训练与验证均显示正增量，仍不足以晋级'
                status = 'C'
            elif (
                baseline['train']['trades'] >= 10
                and baseline['test']['trades'] >= 10
                and combined['test']['netUsdtAtRisk1'] <= 0
                and incremental['test'] <= 0
            ):
                verdict = '验证期未证明相对价格趋势的成本后增量'
                status = 'D'
            else:
                verdict = '成本后增量证据不足'
                status = 'C'
            result[f'lookback{lookback}d'] = {
                'factorId': factor_id,
                'standalone': standalone,
                'combinedWithPriceTrend': combined,
                'incrementalOverBaseline': incremental,
                'ic': ic,
                'status': status,
                'verdict': verdict,
            }
        delta_28_7_test = (
            result['lookback28d']['incrementalOverBaseline']['test']
            - result['lookback7d']['incrementalOverBaseline']['test']
        )
        result['comparison'] = {
            'incremental28Minus7TrainUsdt': (
                result['lookback28d']['incrementalOverBaseline']['train']
                - result['lookback7d']['incrementalOverBaseline']['train']
            ),
            'incremental28Minus7TestUsdt': delta_28_7_test,
            'betterOnTest': '28d' if delta_28_7_test > 0 else '7d' if delta_28_7_test < 0 else 'tie',
        }
        products[symbol] = result
    return {
        'lookbacksDays': [7, 28],
        'signalTiming': 'closed 4H bar -> skip one full 4H bar -> enter next open -> hold 3 bars',
        'factorDirection': 'contrarian to cumulative realized funding; combined requires price trend and funding sign agreement',
        'target': 'forward signed price return for IC; net includes actual holding-period funding and round-trip direct costs',
        'products': products,
        'summary': {
            'supported7d': [
                symbol for symbol in ASSETS
                if products[symbol]['lookback7d']['status'] == 'C'
                and products[symbol]['lookback7d']['verdict'].startswith('内部')
            ],
            'supported28d': [
                symbol for symbol in ASSETS
                if products[symbol]['lookback28d']['status'] == 'C'
                and products[symbol]['lookback28d']['verdict'].startswith('内部')
            ],
            'promotion': False,
        },
    }


def _factor_decay(rows, factor_id):
    train = [row for row in rows if row['phase'] == 'train']
    result = {}
    for horizon in FACTOR_HORIZONS:
        eligible = [row for row in train if horizon in row['decayReturns']]
        result[str(horizon)] = _icing(
            [row['factors'][factor_id] for row in eligible],
            [row['decayReturns'][horizon] for row in eligible],
        )
    initial = result.get('1', {}).get('spearman')
    half_life = None
    stable_through = None
    if initial is not None and abs(initial) > 1e-12:
        for horizon in FACTOR_HORIZONS:
            value = result.get(str(horizon), {}).get('spearman')
            if value is None or _sign(value) != _sign(initial):
                break
            stable_through = horizon
            if half_life is None and abs(value) <= 0.5 * abs(initial):
                half_life = horizon
    return {
        'horizonBars': list(FACTOR_HORIZONS),
        'trainIC': result,
        'halfLifeBars': half_life,
        'sameSignThroughBars': stable_through,
        'basis': 'train 4H close-to-close forward returns; overlapping horizons are descriptive',
    }


def factor_registry_study(panel):
    rows = panel['rows']
    train_rows = _phase_rows(rows, 'train')
    test_rows = _phase_rows(rows, 'test')
    available_specs = [spec for spec in FACTOR_SPECS if 'missingReason' not in spec]
    available_ids = [spec['id'] for spec in available_specs]
    correlations = {}
    for left, right in combinations(available_ids, 2):
        correlations[f'{left}|{right}'] = spearman(
            [row['factors'][left] for row in train_rows],
            [row['factors'][right] for row in train_rows],
        )
    ic_cache = {}
    for factor_id in available_ids:
        ic_cache[factor_id] = {
            'train': _icing(
                [row['factors'][factor_id] for row in train_rows],
                [row['priceReturn'] for row in train_rows],
            ),
            'test': _icing(
                [row['factors'][factor_id] for row in test_rows],
                [row['priceReturn'] for row in test_rows],
            ),
        }
    train_pvalues = [
        spearman_p_value(ic_cache[factor_id]['train']['spearman'], ic_cache[factor_id]['train']['n'])
        for factor_id in available_ids
    ]
    test_pvalues = [
        spearman_p_value(ic_cache[factor_id]['test']['spearman'], ic_cache[factor_id]['test']['n'])
        for factor_id in available_ids
    ]
    family_size = len(FACTOR_SPECS)
    train_holm = holm_adjust(train_pvalues, family_size)
    test_holm = holm_adjust(test_pvalues, family_size)
    multiplicity_map = {}
    for index, factor_id in enumerate(available_ids):
        multiplicity_map[factor_id] = {
            'familySize': family_size,
            'testedHypotheses': len(available_ids),
            'unavailableHypotheses': family_size - len(available_ids),
            'method': 'Holm-Bonferroni two-sided',
            'alpha': 0.05,
            'train': {
                'rawPValue': train_pvalues[index],
                'holmAdjustedPValue': train_holm[index],
                'significant': train_holm[index] <= 0.05,
            },
            'test': {
                'rawPValue': test_pvalues[index],
                'holmAdjustedPValue': test_holm[index],
                'significant': test_holm[index] <= 0.05,
            },
            'significantInBothAfterHolm': (
                train_holm[index] <= 0.05 and test_holm[index] <= 0.05
            ),
        }
    registry = []
    for spec in FACTOR_SPECS:
        factor_id = spec['id']
        base = {
            'id': factor_id,
            'name': spec['name'],
            'category': spec['category'],
            'formula': spec['formula'],
            'mechanism': spec['mechanism'],
            'source': spec['source'],
            'applicability': spec['applicability'],
            'requiredData': spec['requiredData'],
            'fixedHypothesis': True,
        }
        if 'missingReason' in spec:
            registry.append({
                **base,
                'status': 'X',
                'available': False,
                'missingReason': spec['missingReason'],
                'ic': {'train': None, 'test': None},
                'costContribution': None,
                'decay': None,
                'correlation': None,
                'multipleTesting': None,
                'missingRows': len(rows),
                'grade': 'X',
            })
            continue
        ic_train = dict(ic_cache[factor_id]['train'])
        ic_test = dict(ic_cache[factor_id]['test'])
        contribution = {
            phase: _directional_stats(_phase_rows(rows, phase), factor_id)
            for phase in ('train', 'test', 'all')
        }
        peers = []
        for key, value in correlations.items():
            if factor_id in key.split('|') and value is not None:
                other = next(part for part in key.split('|') if part != factor_id)
                peers.append({'id': other, 'spearman': value})
        peers.sort(key=lambda item: (-abs(item['spearman']), item['id']))
        decay = _factor_decay(rows, factor_id)
        both_negative = (
            contribution['train']['trades'] >= 10
            and contribution['test']['trades'] >= 10
            and contribution['train']['netBps'] is not None
            and contribution['test']['netBps'] is not None
            and contribution['train']['netBps'] <= 0
            and contribution['test']['netBps'] <= 0
        )
        grade = 'D' if both_negative else 'C'
        missing_rows = sum(
            not _finite(row['factors'].get(factor_id)) for row in rows
        )
        entry = {
            **base,
            'status': grade,
            'available': True,
            'ic': {'train': ic_train, 'test': ic_test},
            'costContribution': contribution,
            'decay': decay,
            'correlation': {
                'maxAbs': abs(peers[0]['spearman']) if peers else None,
                'strongest': peers[:3],
            },
            'multipleTesting': multiplicity_map[factor_id],
            'missingRows': missing_rows,
            'missingReason': (
                'US holiday-overlap bars excluded as missing'
                if factor_id == 'us_session_effect' and missing_rows else ''
            ),
            'grade': grade,
        }
        if factor_id == 'us_session_effect':
            entry.update({
                'holidayDataStatus': 'X',
                'holidayCalendarAuthoritative': False,
                'holidayTreatment': (
                    'rule-derived NYSE holidays excluded as missing when overlapping; '
                    'authoritative exchange calendar unavailable'
                ),
            })
        registry.append(entry)
    counts = Counter(item['grade'] for item in registry)
    significant_train = [
        factor_id for factor_id in available_ids
        if multiplicity_map[factor_id]['train']['significant']
    ]
    significant_test = [
        factor_id for factor_id in available_ids
        if multiplicity_map[factor_id]['test']['significant']
    ]
    significant_both = [
        factor_id for factor_id in available_ids
        if multiplicity_map[factor_id]['significantInBothAfterHolm']
    ]
    return {
        'hypothesisLimit': 12,
        'hypothesisCount': len(registry),
        'availableCount': sum(item['available'] for item in registry),
        'missingCount': sum(not item['available'] for item in registry),
        'registeredTrialCount': len(FACTOR_SPECS),
        'trialCount': len(available_ids),
        'fixedBaselineRetained': True,
        'fixedBeforeEvaluation': True,
        'adaptiveSearchUsed': False,
        'searchBudget': {
            'maxHypotheses': 12,
            'registeredHypotheses': len(FACTOR_SPECS),
            'evaluatedHypotheses': len(available_ids),
            'unavailableHypotheses': len(FACTOR_SPECS) - len(available_ids),
            'remainingAdaptiveHypotheses': 0,
            'trialsPerHypothesis': 1,
            'trialCount': len(available_ids),
            'fixedBaselineRetained': True,
        },
        'searchProtocol': 'fixed 12 hypotheses; one registry; no trial-based formula search or promotion',
        'correlationBasis': 'training rows only',
        'holidayDataStatus': 'X',
        'holidayCalendarAuthoritative': False,
        'holidayTreatment': (
            'Q29 US-session factor excludes rule-derived NYSE holidays as missing; '
            'authoritative holiday calendar is absent from frames.json'
        ),
        'multiplicity': {
            'method': 'Holm-Bonferroni two-sided',
            'familySize': family_size,
            'testedCount': len(available_ids),
            'unavailableCount': family_size - len(available_ids),
            'alpha': 0.05,
            'testedPeriods': ['train', 'test'],
            'trainSignificant': significant_train,
            'testSignificant': significant_test,
            'significantInBothPeriods': significant_both,
            'note': 'Each period is corrected across the 12 fixed hypotheses; unavailable hypotheses are retained in the family at p=1.',
        },
        'costContributionBasis': 'per-signal sums sized by 1 USDT risk proxy before contract lot rounding; for factor comparison only',
        'gradeCounts': dict(counts),
        'factors': registry,
        'correlations': correlations,
        'missingData': [item['id'] for item in registry if item['status'] == 'X'],
    }


def weekly_direction(frames, symbol, signal_at):
    bars = _closed_prefix(frames['1W']['assets'][symbol]['bars'], signal_at, STEPS['1W'], 8)
    if len(bars) < 4:
        return {'available': False, 'side': 0, 'bars': len(bars), 'return': None}
    value = bars[-1][4] / bars[-4][4] - 1.0
    return {'available': True, 'side': _sign(value), 'bars': len(bars), 'return': value}


def daily_risk(frames, symbol, signal_at):
    bars = _closed_prefix(frames['1D']['assets'][symbol]['bars'], signal_at, STEPS['1D'], 25)
    if len(bars) < 21:
        return {
            'available': False,
            'level': 'unknown',
            'riskScale': 0.0,
            'bars': len(bars),
            'drawdown20': None,
            'atrPct14': None,
            'volShort5': None,
            'volLong20': None,
        }
    closes = [bar[4] for bar in bars]
    returns = [closes[i] / closes[i - 1] - 1.0 for i in range(1, len(closes))]
    drawdown = closes[-1] / max(closes[-20:]) - 1.0
    atr = atr_pct(bars, len(bars), 14)
    vol_long = _stdev(returns[-20:], sample=True) or 0.0
    vol_short = _stdev(returns[-5:], sample=True) or 0.0
    ratio = vol_short / vol_long if vol_long > 1e-12 else 0.0
    if drawdown <= -0.12 or ratio >= 2.5 or atr >= 0.08:
        level, scale = 'halt', 0.0
    elif drawdown <= -0.08 or ratio >= 1.8 or atr >= 0.06:
        level, scale = 'reduced', 0.5
    else:
        level, scale = 'normal', 1.0
    return {
        'available': True,
        'level': level,
        'riskScale': scale,
        'bars': len(bars),
        'drawdown20': drawdown,
        'atrPct14': atr,
        'volShort5': vol_short,
        'volLong20': vol_long,
        'volRatio': ratio,
    }


def hourly_confirmation(frames, symbol, signal_at, side):
    bars = _closed_prefix(frames['1H']['assets'][symbol]['bars'], signal_at, STEPS['1H'], 24)
    if len(bars) < 13:
        return {'available': False, 'side': 0, 'confirmed': False, 'return12h': None}
    value = bars[-1][4] / bars[-13][4] - 1.0
    hourly_side = _sign(value)
    return {
        'available': True,
        'side': hourly_side,
        'confirmed': bool(side and hourly_side == side),
        'return12h': value,
    }


def liquidity_check(frames, symbol, signal_at):
    bars = _closed_prefix(frames['15m']['assets'][symbol]['bars'], signal_at, STEPS['15m'], 60)
    if len(bars) < 60:
        return {
            'available': False,
            'liquid': False,
            'ratio': None,
            'recentMeanQuoteVolume': None,
            'baselineMeanQuoteVolume': None,
            'latestQuoteVolume': None,
            'score': 0.0,
        }
    volumes = [bar[7] for bar in bars]
    recent = _mean(volumes[-12:])
    baseline = _mean(volumes[-60:-12])
    ratio = recent / baseline if baseline and baseline > 0 else 0.0
    latest = volumes[-1]
    liquid = latest > 0 and ratio >= 0.50
    return {
        'available': True,
        'liquid': liquid,
        'ratio': ratio,
        'recentMeanQuoteVolume': recent,
        'baselineMeanQuoteVolume': baseline,
        'latestQuoteVolume': latest,
        'score': max(0.0, min(1.0, ratio / 0.5)),
    }


def timeframe_roles_at(frames, symbol, signal_at, opportunity_side):
    return {
        'weekly': weekly_direction(frames, symbol, signal_at),
        'daily': daily_risk(frames, symbol, signal_at),
        'opportunity4H': {'side': opportunity_side},
        'hourly': hourly_confirmation(frames, symbol, signal_at, opportunity_side),
        'liquidity15m': liquidity_check(frames, symbol, signal_at),
    }


def latest_roles(frames):
    data_end = frames['4H']['end']
    latest = _latest_state_rows(frames)
    result = {}
    for symbol in ASSETS:
        current = latest[symbol]['state']
        side = _opportunity_side(current)
        roles = timeframe_roles_at(frames, symbol, data_end, side)
        result[symbol] = {
            'asOf': data_end,
            'opportunity4H': {
                'side': side,
                'trend': current['trend'],
                'breakout': current['signals']['breakout'],
                'action': current['signals']['action'],
                'correlation': current['correlation'],
            },
            'weekly': roles['weekly'],
            'daily': roles['daily'],
            'hourly': roles['hourly'],
            'liquidity15m': roles['liquidity15m'],
        }
    return result


def _annotate_panel_roles(frames, panel):
    for row in panel['rows']:
        roles = timeframe_roles_at(
            frames, row['symbol'], row['signalAt'], row['state']['opportunitySide']
        )
        row['roles'] = roles
    return panel


ROLE_VARIANTS = (
    ('baseline4h', '仅 4H 机会', False, False, False, False),
    ('plusWeekly', '4H + 1W 方向', True, False, False, False),
    ('plusDaily', '4H + 1W + 1D 风险', True, True, False, False),
    ('plusHourly', '4H + 1W + 1D + 1H 确认', True, True, True, False),
    ('full', '五周期完整分工', True, True, True, True),
    ('ablateWeekly', '完整 - 周线', False, True, True, True),
    ('ablateDaily', '完整 - 日线风险', True, False, True, True),
    ('ablateHourly', '完整 - 1H 确认', True, True, False, True),
    ('ablateLiquidity', '完整 - 15m 流动性', True, True, True, False),
)


def _period_performance(trades):
    ordered = sorted(trades, key=lambda item: (item['signalAt'], item['instance']))
    equity = float(INITIAL)
    peak = equity
    max_drawdown = 0.0
    for trade in ordered:
        equity += trade['netUsdt']
        peak = max(peak, equity)
        max_drawdown = max(max_drawdown, peak - equity)
    return {
        'trades': len(trades),
        'grossUsdt': fsum(trade['grossUsdt'] for trade in ordered),
        'fundingUsdt': fsum(trade['fundingUsdt'] for trade in ordered),
        'costUsdt': fsum(trade['costUsdt'] for trade in ordered),
        'netUsdt': fsum(trade['netUsdt'] for trade in ordered),
        'hitRate': (
            sum(trade['netUsdt'] > 0 for trade in ordered) / len(ordered)
            if ordered else None
        ),
        'maxClosedDrawdownUsdt': max_drawdown,
        'endingEquityUsdt': equity,
    }


ROLE_ABLATIONS = (
    ('weekly', '周线方向', 'ablateWeekly'),
    ('daily', '日线风险', 'ablateDaily'),
    ('hourly', '1H 确认', 'ablateHourly'),
    ('liquidity', '15m 流动性', 'ablateLiquidity'),
)


def _role_marginal_verdicts(results):
    indexed = {item['key']: item for item in results}
    if 'full' not in indexed:
        raise ValueError('missing full variant')
    full = indexed['full']
    verdicts = []
    for role, label, ablation_key in ROLE_ABLATIONS:
        if ablation_key not in indexed:
            raise ValueError(f'missing ablation variant: {ablation_key}')
        ablation = indexed[ablation_key]
        train_delta = full['train']['netUsdt'] - ablation['train']['netUsdt']
        test_delta = full['test']['netUsdt'] - ablation['test']['netUsdt']
        supported = train_delta > 0 and test_delta > 0
        verdicts.append({
            'role': role,
            'label': label,
            'comparisonBasis': 'full minus single-role ablation; positive means the role improves the full configuration',
            'treatment': 'full',
            'control': ablation_key,
            'trainDeltaUsdt': train_delta,
            'testDeltaUsdt': test_delta,
            'supportedInBothPeriods': supported,
            'statisticalSignificanceClaimed': False,
            'status': '内部两段算术差为正，仍不晋级' if supported else '未证明独立正边际贡献',
        })
    return verdicts


def timeframe_ablation(frames, panel):
    _annotate_panel_roles(frames, panel)
    rows_by_time = defaultdict(list)
    for row in panel['rows']:
        rows_by_time[row['signalAt']].append(row)
    results = []
    for key, name, weekly_gate, daily_gate, hourly_gate, liquidity_gate in ROLE_VARIANTS:
        trades = []
        rejections = Counter()
        for signal_at in sorted(rows_by_time):
            requests = []
            row_lookup = {}
            for row in sorted(rows_by_time[signal_at], key=lambda item: item['symbol']):
                side = row['state']['opportunitySide']
                if not side:
                    rejections['no_4h_opportunity'] += 1
                    continue
                roles = row['roles']
                if weekly_gate and roles['weekly']['side'] != side:
                    rejections['weekly_not_aligned'] += 1
                    continue
                if daily_gate and roles['daily']['riskScale'] <= 0:
                    rejections['daily_risk_halt'] += 1
                    continue
                if hourly_gate and not roles['hourly']['confirmed']:
                    rejections['hourly_not_confirmed'] += 1
                    continue
                if liquidity_gate and not roles['liquidity15m']['liquid']:
                    rejections['liquidity_insufficient'] += 1
                    continue
                risk_budget = 1.0
                if daily_gate:
                    risk_budget *= roles['daily']['riskScale']
                asset = frames['4H']['assets'][row['symbol']]
                sized = size_contract(
                    row['entryPrice'], row['distance'], risk_budget,
                    asset['unit'], asset['lot'], asset['minimum'],
                    capital=INITIAL, gross_cap=PORTFOLIO_POLICY['grossUsdt']
                )
                if not sized['feasible']:
                    rejections['contract_or_risk_infeasible'] += 1
                    continue
                instance = f'{key}:{row["symbol"]}:{signal_at}:{side}'
                request = {
                    'instance': instance,
                    'signalId': f'{row["symbol"]}:{signal_at}',
                    'strategy': key,
                    'symbol': row['symbol'],
                    'side': side,
                    'notionalUsdt': sized['notionalUsdt'],
                    'plannedRiskUsdt': sized['plannedRiskUsdt'],
                    'stopRate': sized['stopRate'],
                    'roundTripCostRate': sized['roundTripCostRate'],
                    'contracts': sized['contracts'],
                    'lot': asset['lot'],
                    'minimum': asset['minimum'],
                    'leverage': 1.0,
                    'costGatePass': True,
                    'triggered': True,
                    'allowScale': True,
                    'holdingHours': 12.0,
                    'row': row,
                    'riskBudgetUsdt': risk_budget,
                }
                requests.append(request)
                row_lookup[instance] = row
            allocated = allocate_portfolio(requests)
            for item in allocated['rejected']:
                for reason in item['reasons']:
                    rejections[reason] += 1
            for idea in allocated['decisions']:
                row = row_lookup[idea['instance']]
                side = idea['side']
                notional = idea['notionalUsdt']
                price = side * row['priceReturn']
                funding = -side * row['fundingSum']
                gross = price + funding
                cost = row['costRate']
                trades.append({
                    'instance': idea['instance'],
                    'signalAt': row['signalAt'],
                    'phase': row['phase'],
                    'symbol': row['symbol'],
                    'notionalUsdt': notional,
                    'grossUsdt': notional * gross,
                    'fundingUsdt': notional * funding,
                    'costUsdt': notional * cost,
                    'netUsdt': notional * (gross - cost),
                })
        train = [trade for trade in trades if trade['phase'] == 'train']
        test = [trade for trade in trades if trade['phase'] == 'test']
        results.append({
            'key': key,
            'name': name,
            'gates': {
                'weeklyDirection': weekly_gate,
                'dailyRisk': daily_gate,
                'hourlyConfirmation': hourly_gate,
                'liquidity15m': liquidity_gate,
            },
            'train': _period_performance(train),
            'test': _period_performance(test),
            'all': _period_performance(trades),
            'rejections': dict(rejections),
        })
    indexed = {item['key']: item for item in results}
    baseline_net = indexed['baseline4h']['all']['netUsdt']
    for item in results:
        item['differenceVsBaseline'] = {
            'trainNetUsdt': item['train']['netUsdt'] - indexed['baseline4h']['train']['netUsdt'],
            'testNetUsdt': item['test']['netUsdt'] - indexed['baseline4h']['test']['netUsdt'],
            'allNetUsdt': item['all']['netUsdt'] - baseline_net,
            'testTrades': item['test']['trades'] - indexed['baseline4h']['test']['trades'],
        }
    verdicts = _role_marginal_verdicts(results)
    return {
        'roleDefinitions': {
            '1W': 'last completed weekly close vs 3 weeks earlier',
            '1D': '20-day drawdown, 5d/20d volatility ratio and ATR14 risk scale',
            '4H': 'equal vote of fixed trend, breakout and price-action sides',
            '1H': '12-hour hourly trend must equal 4H side',
            '15m': 'latest 12-bar quote volume >= 50% of prior 48-bar mean',
        },
        'variants': results,
        'roleVerdicts': verdicts,
        'marginalContributionBasis': 'each role compares full against the single-role ablation',
        'latestRoles': latest_roles(frames),
        'conclusion': '仅作单周期与消融诊断；样本跨越有限，不自动把辅助周期接入主策略。',
    }


def _return_series(rows):
    closes = [row[4] for row in rows]
    return [closes[i] / closes[i - 1] - 1.0 for i in range(1, len(closes))], rows[1:]


def _lead_lag_side(frames, split, left_symbol, right_symbol, label):
    left = frames['15m']['assets'][left_symbol]['bars']
    right = frames['15m']['assets'][right_symbol]['bars']
    left_ret, left_rows = _return_series(left)
    right_ret, right_rows = _return_series(right)
    lags = (1, 2, 4, 8)
    lag_rows = []
    for lag in lags:
        train_x, train_y, test_x, test_y = [], [], [], []
        for index in range(lag, min(len(left_ret), len(right_ret))):
            timestamp = right_rows[index][0]
            x = left_ret[index - lag]
            y = right_ret[index]
            previous_timestamp = right_rows[index - lag][0]
            if timestamp < split:
                if previous_timestamp < split:
                    train_x.append(x)
                    train_y.append(y)
            elif previous_timestamp >= split:
                test_x.append(x)
                test_y.append(y)
        lag_rows.append({
            'lagBars': lag,
            'lagMinutes': lag * 15,
            'train': _icing(train_x, train_y),
            'test': _icing(test_x, test_y),
        })
    usable = [item for item in lag_rows if item['train']['spearman'] is not None]
    best = max(
        usable,
        key=lambda item: (abs(item['train']['spearman']), -item['lagBars'])
    ) if usable else None
    return {
        'direction': f'{left_symbol}->{right_symbol}',
        'label': label,
        'frame': '15m',
        'selectionBasis': 'lag chosen by largest absolute train Spearman correlation, then evaluated unchanged on test',
        'lags': lag_rows,
        'bestTrainLagBars': best['lagBars'] if best else None,
        'trainBestIC': best['train']['spearman'] if best else None,
        'testAtBestLagIC': best['test']['spearman'] if best else None,
        'testSameSignAsTrain': bool(
            best and best['test']['spearman'] is not None
            and _sign(best['test']['spearman']) == _sign(best['train']['spearman'])
        ),
    }


def _gold_risk_states(frames, split):
    data = frames['4H']
    aligned = {symbol: data['assets'][symbol]['bars'] for symbol in ASSETS}
    length = min(len(aligned[symbol]) for symbol in ASSETS)
    returns = {
        symbol: [
            aligned[symbol][i][4] / aligned[symbol][i - 1][4] - 1.0
            for i in range(length)
        ]
        for symbol in ASSETS
    }
    buckets = {
        'riskOn': {'train': [], 'test': []},
        'riskOff': {'train': [], 'test': []},
    }
    for i in range(13, length):
        risk_basket = _mean(returns[symbol][i] for symbol in ('BTC', 'QQQ', 'SPY'))
        gold = returns['XAU'][i]
        past_basket = fsum(
            _mean(returns[symbol][j] for symbol in ('BTC', 'QQQ', 'SPY'))
            for j in range(i - 12, i)
        )
        state_name = 'riskOn' if past_basket >= 0 else 'riskOff'
        phase = 'train' if aligned['BTC'][i][0] < split else 'test'
        buckets[state_name][phase].append((gold, risk_basket))
    output = {}
    for state_name, phases in buckets.items():
        output[state_name] = {}
        for phase in ('train', 'test'):
            pairs = phases[phase]
            output[state_name][phase] = _icing(
                [pair[0] for pair in pairs],
                [pair[1] for pair in pairs],
            )
    return {
        'frame': '4H',
        'riskAssetBasket': ['BTC', 'QQQ', 'SPY'],
        'stateRule': 'previous 12-bar cumulative risk-basket return >= 0 = riskOn, else riskOff',
        'states': output,
        'descriptiveOnly': True,
    }


def _us_open_btc_volatility(frames, split):
    bars = frames['15m']['assets']['BTC']['bars']
    rows = {'open': {'train': [], 'test': []}, 'other': {'train': [], 'test': []}}
    missing_holiday_bars = 0
    missing_holiday_dates = set()
    for i in range(1, len(bars)):
        timestamp = bars[i][0]
        if timestamp == bars[i - 1][0] + STEPS['15m']:
            value = abs(bars[i][4] / bars[i - 1][4] - 1.0) * 10000.0
        else:
            value = abs(bars[i][4] / bars[i][1] - 1.0) * 10000.0
        session = _us_session_bucket(timestamp)
        if session == 'holiday_missing':
            missing_holiday_bars += 1
            missing_holiday_dates.add(eastern_timestamp(timestamp).date().isoformat())
            continue
        bucket = 'open' if session == 'open' else 'other'
        phase = 'train' if timestamp < split else 'test'
        rows[bucket][phase].append(value)
    def describe(values):
        return {
            'n': len(values),
            'meanAbsBps': _mean(values),
            'medianAbsBps': _quantile(values, 0.5),
            'stdevBps': _stdev(values, sample=True),
            'p90AbsBps': _quantile(values, 0.9),
        }
    result = {}
    for bucket in ('open', 'other'):
        result[bucket] = {phase: describe(rows[bucket][phase]) for phase in ('train', 'test')}
    ratios = {}
    for phase in ('train', 'test'):
        open_stats, other_stats = result['open'][phase], result['other'][phase]
        ratios[phase] = {
            'meanRatio': (
                open_stats['meanAbsBps'] / other_stats['meanAbsBps']
                if open_stats['meanAbsBps'] and other_stats['meanAbsBps'] else None
            ),
            'medianRatio': (
                open_stats['medianAbsBps'] / other_stats['medianAbsBps']
                if open_stats['medianAbsBps'] and other_stats['medianAbsBps'] else None
            ),
            'stdevRatio': (
                open_stats['stdevBps'] / other_stats['stdevBps']
                if open_stats['stdevBps'] and other_stats['stdevBps'] else None
            ),
        }
    return {
        'frame': '15m',
        'symbol': 'BTC',
        'openWindowEastern': 'weekday 09:30-16:00',
        'openWindowUtc': (
            '13:30-20:00 UTC during US daylight time; '
            '14:30-21:00 UTC during US standard time'
        ),
        'timezoneBasis': 'US Eastern regular session via US DST rules; source timestamps are UTC',
        'sessionTimezoneWarning': (
            'US equity regular session is 09:30-16:00 Eastern, not 09:30-16:00 UTC; '
            'UTC timestamps are converted with US DST rules'
        ),
        'holidayTreatment': (
            'rule-derived NYSE holidays are excluded as missing from both open and other buckets'
        ),
        'holidayCalendarAuthoritative': False,
        'holidayDataStatus': 'X',
        'missingHolidayBars': missing_holiday_bars,
        'missingHolidayDates': sorted(missing_holiday_dates),
        'dstHandled': True,
        'buckets': result,
        'ratios': ratios,
        'consistentHigherOpenVolatility': all(
            ratios[phase]['meanRatio'] is not None and ratios[phase]['meanRatio'] > 1.0
            for phase in ('train', 'test')
        ),
        'descriptiveOnly': True,
    }


def _relative_strength(frames, split):
    qqq = frames['4H']['assets']['QQQ']
    spy = frames['4H']['assets']['SPY']
    bars_q, bars_s = qqq['bars'], spy['bars']
    common = min(len(bars_q), len(bars_s))
    train, test = [], []
    for i in range(6, common - 5):
        if bars_q[i][0] // STEP % 4:
            continue
        signal_at = bars_q[i][0] + STEP
        exit_at = bars_q[i][0] + 5 * STEP
        if exit_at < split:
            phase = 'train'
        elif signal_at >= split:
            phase = 'test'
        else:
            continue
        momentum = (
            math.log(bars_q[i][4] / bars_q[i - 6][4])
            - math.log(bars_s[i][4] / bars_s[i - 6][4])
        )
        entry_q, exit_q = bars_q[i + 2][1], bars_q[i + 5][1]
        entry_s, exit_s = bars_s[i + 2][1], bars_s[i + 5][1]
        relative = (exit_q / entry_q - 1.0) - (exit_s / entry_s - 1.0)
        funding_q, _ = _funding_sum(qqq, bars_q[i][0] + 2 * STEP, exit_at)
        funding_s, _ = _funding_sum(spy, bars_q[i][0] + 2 * STEP, exit_at)
        record = {
            'factor': momentum,
            'relativeReturn': relative,
            'fundingQ': funding_q,
            'fundingS': funding_s,
            'costRate': (
                1.0 + exit_q / entry_q
            ) * COST_POLICY['perSideDirectRate'] + (
                1.0 + exit_s / entry_s
            ) * COST_POLICY['perSideDirectRate'],
        }
        (train if phase == 'train' else test).append(record)
    def evaluate(rows):
        trades = []
        for item in rows:
            side = _sign(item['factor'])
            if not side:
                continue
            price = side * item['relativeReturn']
            funding = -side * (item['fundingQ'] - item['fundingS'])
            gross = price + funding
            cost = item['costRate']
            trades.append((gross, cost, gross - cost))
        return {
            'observations': len(rows),
            'trades': len(trades),
            'grossBps': _mean(item[0] for item in trades) * 10000.0 if trades else None,
            'costBps': _mean(item[1] for item in trades) * 10000.0 if trades else None,
            'netBps': _mean(item[2] for item in trades) * 10000.0 if trades else None,
            'netUsdtAt70PerLeg': _mean(item[2] for item in trades) * 140.0 if trades else 0.0,
        }
    qqq_ret, qqq_rows = _return_series(bars_q)
    spy_ret, spy_rows = _return_series(bars_s)
    pairs = [
        (a, b, row[0] < split)
        for a, b, row in zip(qqq_ret, spy_ret, spy_rows)
    ]
    return {
        'frame': '4H',
        'sampling': 'fixed UTC phase every 16h; 12h holding periods do not overlap',
        'factor': '24h QQQ relative return over SPY',
        'target': 'next delayed 12h relative return',
        'ic': {
            'train': _icing([x['factor'] for x in train], [x['relativeReturn'] for x in train]),
            'test': _icing([x['factor'] for x in test], [x['relativeReturn'] for x in test]),
        },
        'performanceAt70UsdtPerLeg': {
            phase: evaluate(train if phase == 'train' else test)
            for phase in ('train', 'test')
        },
        'returnCorrelation': {
            'train': _icing([x[0] for x in pairs if x[2]], [x[1] for x in pairs if x[2]]),
            'test': _icing([x[0] for x in pairs if not x[2]], [x[1] for x in pairs if not x[2]]),
        },
        'descriptiveOnly': True,
    }


def _weekend_activity(frames, split):
    rows = {}
    for symbol in ASSETS:
        bars = frames['15m']['assets'][symbol]['bars']
        buckets = {'weekend': {'train': [], 'test': []}, 'weekday': {'train': [], 'test': []}}
        zeros = {'weekend': 0, 'weekday': 0}
        for bar in bars:
            is_weekend = _beijing_weekday_from_index(bar[0]) >= 5
            bucket = 'weekend' if is_weekend else 'weekday'
            phase = 'train' if bar[0] < split else 'test'
            buckets[bucket][phase].append(bar[7])
            zeros[bucket] += int(bar[7] <= 0)
        output = {}
        for bucket in ('weekend', 'weekday'):
            output[bucket] = {}
            for phase in ('train', 'test'):
                values = buckets[bucket][phase]
                output[bucket][phase] = {
                    'bars': len(values),
                    'medianQuoteVolume': _quantile(values, 0.5),
                    'meanQuoteVolume': _mean(values),
                }
        ratios = {}
        for phase in ('train', 'test'):
            wk = output['weekend'][phase]['medianQuoteVolume']
            weekday = output['weekday'][phase]['medianQuoteVolume']
            ratios[phase] = wk / weekday if wk is not None and weekday else None
        rows[symbol] = {
            'timezone': 'Asia/Shanghai',
            'buckets': output,
            'medianRatioWeekendToWeekday': ratios,
            'zeroVolumeBars': zeros,
        }
    return rows


def cross_market_study(frames, panel):
    split = panel['split']
    return {
        'leadLag': {
            'qqqLeadsBtc': _lead_lag_side(frames, split, 'QQQ', 'BTC', '纳指领先 BTC'),
            'btcLeadsQqq': _lead_lag_side(frames, split, 'BTC', 'QQQ', 'BTC 领先纳指'),
            'descriptiveOnly': True,
        },
        'goldRiskCorrelation': _gold_risk_states(frames, split),
        'usOpenBtcVolatility': _us_open_btc_volatility(frames, split),
        'qqqSpyRelativeStrength': _relative_strength(frames, split),
        'weekendActivity': _weekend_activity(frames, split),
        'unavailable': [
            {
                'id': 'macroCommonRisk',
                'status': 'X',
                'reason': '本地 frames.json 无 CPI、非农、FOMC 时间表和宏观数据，不能检验事件共同风险。',
                'requiredData': ['event timestamps', 'consensus and actual macro releases'],
            },
            {
                'id': 'spotPerpDeviationWhenUsClosed',
                'status': 'X',
                'reason': '本地 frames.json 仅含 24/7 USDT 永续，没有 QQQ/SPY 现货或休市同步锚。',
                'requiredData': ['synchronized QQQ/SPY spot and perpetual prices'],
            },
        ],
    }


def _latest_state_rows(frames):
    data = frames['4H']
    bars = data['assets']['BTC']['bars']
    states, _ = snapshot(data, len(bars) - 1, '4H')
    result = {}
    for symbol in ASSETS:
        result[symbol] = {
            'state': states[symbol],
            'barIndex': len(bars) - 1,
            'cost': data['assets'][symbol]['bars'][-1][4],
        }
    return result


def _holding_bars(holding_hours):
    if not _finite(holding_hours) or holding_hours <= 0:
        raise ValueError('holding hours must be positive')
    raw = float(holding_hours) / (STEP / HOUR)
    bars = round(raw)
    if bars < 1 or abs(raw - bars) > 1e-9:
        raise ValueError('holding hours must be a positive multiple of 4h for the 4H study')
    return int(bars)


def opportunity_return_samples(frames, rows, symbol, side, holding_hours, split):
    holding_bars = _holding_bars(holding_hours)
    if side not in (-1, 1):
        raise ValueError('side must be -1 or 1')
    asset = frames['4H']['assets'][symbol]
    bars = asset['bars']
    samples = []
    for row in rows:
        if row['symbol'] != symbol:
            continue
        if row.get('state', {}).get('opportunitySide') != side:
            continue
        index = row.get('barIndex')
        if index is None:
            continue
        entry_index = index + 2
        exit_index = entry_index + holding_bars
        if exit_index >= len(bars):
            continue
        entry_at = bars[entry_index][0]
        exit_at = bars[exit_index][0]
        if entry_at + holding_bars * STEP != exit_at:
            continue
        if exit_at >= split:
            continue
        entry_price = bars[entry_index][1]
        exit_price = bars[exit_index][1]
        funding_sum, funding_count = _funding_sum(asset, entry_at, exit_at)
        cost_rate = (1.0 + exit_price / entry_price) * COST_POLICY['perSideDirectRate']
        price = side * (exit_price / entry_price - 1.0)
        funding_cost = side * funding_sum
        net = price - funding_cost - cost_rate
        samples.append({
            'barIndex': index,
            'entryAt': entry_at,
            'exitAt': exit_at,
            'entryPrice': entry_price,
            'exitPrice': exit_price,
            'holdingHours': float(holding_hours),
            'fundingCount': funding_count,
            'priceReturn': price,
            'fundingCost': funding_cost,
            'costRate': cost_rate,
            'net': net,
        })
    return samples


def existing_position_correlation(frames, candidate_symbol, candidate_side,
                                  candidate_holding_hours, existing, split):
    candidate_bars = _holding_bars(candidate_holding_hours)
    if candidate_side not in (-1, 1):
        raise ValueError('candidate side must be -1 or 1')
    if not existing:
        return {
            'available': True,
            'value': 0.0,
            'maxAbs': 0.0,
            'peers': [],
            'candidateHoldingHours': float(candidate_holding_hours),
            'reason': 'no_existing_positions_provided',
        }
    normalised = []
    for position in existing:
        if not isinstance(position, dict):
            return {
                'available': False,
                'value': None,
                'maxAbs': None,
                'peers': [],
                'candidateHoldingHours': float(candidate_holding_hours),
                'reason': 'existing_position_invalid',
            }
        symbol = position.get('symbol')
        side_raw = position.get('side')
        try:
            side = int(side_raw) if not isinstance(side_raw, bool) and float(side_raw) in (-1.0, 1.0) else 0
        except (TypeError, ValueError):
            side = 0
        hours = position.get('holdingHours', position.get('horizonHours'))
        if symbol not in ASSETS or side not in (-1, 1) or hours is None:
            return {
                'available': False,
                'value': None,
                'maxAbs': None,
                'peers': [],
                'candidateHoldingHours': float(candidate_holding_hours),
                'reason': 'existing_position_symbol_side_or_horizon_missing',
            }
        try:
            bars = _holding_bars(hours)
        except ValueError:
            return {
                'available': False,
                'value': None,
                'maxAbs': None,
                'peers': [],
                'candidateHoldingHours': float(candidate_holding_hours),
                'reason': 'existing_position_horizon_invalid',
            }
        normalised.append({
            'symbol': symbol,
            'side': side,
            'holdingHours': float(hours),
            'holdingBars': bars,
        })
    reference = frames['4H']['assets'][candidate_symbol]['bars']
    for position in normalised:
        bars = frames['4H']['assets'][position['symbol']]['bars']
        length = min(len(reference), len(bars))
        if any(reference[i][0] != bars[i][0] for i in range(length)):
            return {
                'available': False,
                'value': None,
                'maxAbs': None,
                'peers': [],
                'candidateHoldingHours': float(candidate_holding_hours),
                'reason': 'existing_position_timestamp_misaligned',
            }
    max_bars = max(
        [candidate_bars] + [position['holdingBars'] for position in normalised]
    )
    step_bars = max(4, max_bars)
    peers = []
    for position in normalised:
        existing_symbol = position['symbol']
        candidate_asset = frames['4H']['assets'][candidate_symbol]
        existing_asset = frames['4H']['assets'][existing_symbol]
        candidate_price = candidate_asset['bars']
        existing_price = existing_asset['bars']
        cand_values, existing_values = [], []
        maximum_usable = min(len(candidate_price), len(existing_price))
        for signal_index in range(0, maximum_usable - 2 - max_bars + 1, step_bars):
            entry_index = signal_index + 2
            candidate_exit = entry_index + candidate_bars
            existing_exit = entry_index + position['holdingBars']
            latest_exit_index = max(candidate_exit, existing_exit)
            if latest_exit_index >= maximum_usable:
                continue
            if reference[latest_exit_index][0] >= split:
                continue
            cand_return = (
                candidate_price[candidate_exit][1] / candidate_price[entry_index][1] - 1.0
            )
            existing_return = (
                existing_price[existing_exit][1] / existing_price[entry_index][1] - 1.0
            )
            cand_values.append(candidate_side * cand_return)
            existing_values.append(position['side'] * existing_return)
        metrics = _icing(cand_values, existing_values)
        if metrics['pearson'] is None:
            return {
                'available': False,
                'value': None,
                'maxAbs': None,
                'peers': [],
                'candidateHoldingHours': float(candidate_holding_hours),
                'reason': 'insufficient_existing_correlation_samples',
            }
        peers.append({
            'symbol': existing_symbol,
            'side': position['side'],
            'holdingHours': position['holdingHours'],
            'holdingBars': position['holdingBars'],
            'correlation': metrics['pearson'],
            'spearman': metrics['spearman'],
            'n': metrics['n'],
        })
    strongest = max(peers, key=lambda item: abs(item['correlation']))
    return {
        'available': True,
        'value': strongest['correlation'],
        'maxAbs': abs(strongest['correlation']),
        'peers': peers,
        'candidateHoldingHours': float(candidate_holding_hours),
        'stepBars': step_bars,
        'basis': 'training windows only; each existing position uses its own holding horizon',
        'reason': 'provided_existing_positions',
    }


def _insufficient_gate(uncertainty, tail_reserve, holding_hours):
    scenarios = {}
    for rate in COST_SCENARIO_RATES:
        opportunity_bps = (
            rate * holding_hours / (365.0 * 24.0) * 10000.0
        )
        scenarios[f'{int(round(rate * 100))}%'] = {
            'pass': False,
            'reasons': ['insufficient_training_observations'],
            'grossReturnBps': None,
            'componentsBps': None,
            'expectedNetBps': None,
            'riskAdjustedNetBps': None,
            'expectedNetUsdt': None,
            'riskAdjustedNetUsdt': None,
            'uncertaintyBps': uncertainty,
            'tailReserveBps': tail_reserve,
            'policy': {
                'capitalOpportunityAnnual': rate,
                'capitalOpportunityBps': opportunity_bps,
            },
        }
    return scenarios


def opportunity_and_gate_study(frames, audit, panel, sizing, *,
                               existing=None, holding_hours=12.0):
    del audit, sizing
    _holding_bars(holding_hours)
    rows = panel['rows']
    latest = _latest_state_rows(frames)
    existing = list(existing or [])
    candidates = []
    for symbol in ASSETS:
        latest_state = latest[symbol]['state']
        current_side = _opportunity_side(latest_state)
        latest_roles = timeframe_roles_at(frames, symbol, frames['4H']['end'], current_side)
        for side in (1, -1):
            samples = opportunity_return_samples(
                frames, rows, symbol, side, holding_hours, panel['split']
            )
            enough = len(samples) >= 6
            if enough:
                prices = [item['priceReturn'] for item in samples]
                funding_costs = [item['fundingCost'] for item in samples]
                nets = [item['net'] for item in samples]
                gross_bps = _mean(prices) * 10000.0
                standard_error = (_stdev(prices, sample=True) or 0.0) / math.sqrt(len(prices)) * 10000.0
                uncertainty = 1.645 * standard_error
                tail_reserve = max(0.0, -_quantile(prices, 0.05) * 10000.0)
                funding_cost_bps = _mean(funding_costs) * 10000.0
                reliability = sum(value > 0 for value in nets) / len(nets)
            else:
                gross_bps = None
                uncertainty = 0.0
                tail_reserve = 0.0
                funding_cost_bps = 0.0
                reliability = 0.5
            base_sizing = size_contract(
                latest[symbol]['cost'],
                max(0.005, latest_state['distance']),
                1.0,
                frames['4H']['assets'][symbol]['unit'],
                frames['4H']['assets'][symbol]['lot'],
                frames['4H']['assets'][symbol]['minimum'],
                capital=INITIAL,
                gross_cap=PORTFOLIO_POLICY['grossUsdt'],
            )
            if enough:
                gate_scenarios = evaluate_cost_gate_scenarios(
                    gross_bps,
                    holding_hours,
                    funding_cost_bps=funding_cost_bps,
                    uncertainty_bps=uncertainty,
                    tail_reserve_bps=tail_reserve,
                    notional_usdt=base_sizing['notionalUsdt'],
                )
                gate = gate_scenarios['5%']
            else:
                gate_scenarios = _insufficient_gate(
                    uncertainty, tail_reserve, holding_hours
                )
                gate = gate_scenarios['5%']
            correlation_result = existing_position_correlation(
                frames, symbol, side, holding_hours, existing, panel['split']
            )
            correlation = correlation_result['value']
            market_correlation_context = abs(latest_state['correlation'])
            marginal_risk = base_sizing['plannedRiskUsdt'] * (
                1.0 + 0.25 * max(0.0, correlation or 0.0)
            )
            spread_cost = base_sizing['notionalUsdt'] * 2.0 * COST_POLICY['spreadBpsPerSide'] / 10000.0
            triggered = current_side == side
            expected_net = gate['expectedNetUsdt'] if gate['expectedNetUsdt'] is not None else 0.0
            scored = score_opportunity(
                expected_net_usdt=expected_net,
                potential_loss_usdt=base_sizing['plannedRiskUsdt'],
                spread_cost_usdt=spread_cost,
                reliability=reliability,
                liquidity=latest_roles['liquidity15m']['score'],
                correlation=correlation if correlation_result['available'] else None,
                holding_hours=holding_hours,
                marginal_risk_usdt=marginal_risk,
                gate_pass=gate['pass'],
                triggered=triggered,
            )
            allocation_gate_pass = bool(gate['pass'] and correlation_result['available'])
            candidates.append({
                'instance': f'opportunity:{symbol}:{side}:{frames["4H"]["end"]}',
                'signalId': f'4h:{symbol}:{side}:{frames["4H"]["end"]}',
                'symbol': symbol,
                'side': side,
                'triggered': triggered,
                'current4HSide': current_side,
                'trainingObservations': len(samples),
                'expectedReturnSignal': 'opportunitySide',
                'expectedGrossBps': gross_bps,
                'expectedNetBps': gate['expectedNetBps'],
                'riskAdjustedNetBps': gate['riskAdjustedNetBps'],
                'expectedNetUsdt': expected_net,
                'riskAdjustedNetUsdt': gate['riskAdjustedNetUsdt'],
                'potentialLossUsdt': base_sizing['plannedRiskUsdt'],
                'tailReserveBps': tail_reserve,
                'uncertaintyBps': uncertainty,
                'spreadCostUsdt': spread_cost,
                'reliability': reliability,
                'liquidity': latest_roles['liquidity15m']['score'],
                'correlation': correlation,
                'correlationMaxAbs': correlation_result['maxAbs'],
                'correlationComparison': correlation_result,
                'marketCorrelationContext': market_correlation_context,
                'holdingHours': float(holding_hours),
                'marginalRiskUsdt': marginal_risk,
                'score': scored['score'],
                'scoreComponents': scored['components'],
                'eligible': scored['eligible'],
                'gatePass': gate['pass'],
                'costGatePassRaw': gate['pass'],
                'reason': scored['reason'] or ('训练期成本后安全净期望为正' if gate['pass'] else ''),
                'gate': gate,
                'gateScenarios': gate_scenarios,
                'sizing': base_sizing,
                'leverage': 1.0,
                'stopRate': base_sizing['stopRate'],
                'roundTripCostRate': base_sizing['roundTripCostRate'],
                'notionalUsdt': base_sizing['notionalUsdt'],
                'plannedRiskUsdt': base_sizing['plannedRiskUsdt'],
                'contracts': base_sizing['contracts'],
                'lot': base_sizing['lot'],
                'minimum': base_sizing['minimum'],
                'costGatePass': allocation_gate_pass,
                'allowScale': True,
            })
    candidates.sort(key=lambda item: (-item['score'], item['symbol'], -item['side']))
    for rank, item in enumerate(candidates, 1):
        item['rank'] = rank
    eligible = [item for item in candidates if item['eligible']]
    allocation_fields = (
        'instance', 'signalId', 'symbol', 'side', 'triggered', 'costGatePass',
        'allowScale', 'notionalUsdt', 'plannedRiskUsdt', 'stopRate',
        'roundTripCostRate', 'holdingHours', 'contracts', 'lot',
        'minimum', 'leverage', 'score', 'rank',
    )
    requests = [
        {key: item[key] for key in allocation_fields}
        for item in candidates
    ]
    allocated = allocate_portfolio(requests, leverage_by_product={symbol: 1.0 for symbol in ASSETS})
    accepted_instances = {item['instance'] for item in allocated['decisions']}
    selected = [item for item in eligible if item['instance'] in accepted_instances]
    if not eligible:
        decision_text = (
            OFFLINE_POSITION_STATEMENT_ZH
            + ' 所有离线候选均未同时满足触发与成本后安全净期望。'
        )
    elif not selected:
        decision_text = OFFLINE_POSITION_STATEMENT_ZH + ' 候选未获组合预算或杠杆检查批准。'
    else:
        decision_text = OFFLINE_POSITION_STATEMENT_ZH + ' 仅列出通过研究门槛的候选，不自动晋级或下单。'
    return {
        'opportunity': {
            'formula': {
                'edgeRatio': '50 * tanh(expectedNet / (potentialLoss + marginalRisk + spreadCost))',
                'dailyEdge': '20 * tanh(expectedNet / max(0.25, holdingHours / 24))',
                'reliability': '20 * (2 * reliability - 1)',
                'liquidity': '10 * liquidity',
                'penalties': '10*max(0,corr) + 5*spreadRatio + 5*holdingPenalty + 10*marginalRiskRatio',
                'marginalRisk': 'plannedRisk * (1 + 0.25 * max(0, correlationWithExisting))',
                'correlation': 'training-window Pearson correlation against each provided existing position using its own holding horizon',
                'expectedReturn': 'training samples filtered by full opportunitySide and evaluated over the configured holding horizon',
            },
            'holdingHours': float(holding_hours),
            'existingPositionsProvided': len(existing),
            'correlationBasis': (
                'no existing positions supplied; existing correlation set to 0 and current account positions remain unverified'
                if not existing else
                'candidate compared with provided existing positions over each position holding horizon'
            ),
            'candidates': candidates,
            'selected': [item['instance'] for item in selected],
            'rankedCount': len(candidates),
            'eligibleCount': len(eligible),
            'selectedCount': len(selected),
            'decision': decision_text,
        },
        'portfolio': allocated,
    }
