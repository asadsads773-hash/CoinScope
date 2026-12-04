# 四品种小额自用量化验证计划

文档版本 v1.3。总资金按 **300 USDT** 记录。四个永续合约都观察 **15 分钟和 4 小时**，先模拟验证，再逐个考虑实盘。

## 1. 固定资金设置

| 设置 | 计划值 |
| --- | ---: |
| 总资金 | 300 USDT |
| 每个品种的开仓保证金预算 | 10 USDT |
| 逐仓杠杆 | 3 倍 |
| 每个品种的目标开仓名义金额 | 30 USDT |
| 四个品种同时各有一仓的计划保证金 | 40 USDT |
| 保留资金 | 260 USDT |

CoinScope 表单里的「每策略单位金额」是**名义交易金额**。在 [模拟盘和实盘量化说明](QUANT_LIVE_TRADING.md) 所述工作台里填 **30 USDT**，逐仓杠杆填 **3**。同一品种的两个周期共用 **10 USDT** 保证金额度，模拟盘和实盘各自同一时刻只运行该品种的一个周期。按该品种合约步长向下折算张数。启动前核对策略的实际开仓张数、最大持仓和是否会加仓。若一单位超过预算，或向下取整后小于最小委托量，该品种继续观察，等待可在预算内执行。当前杠杆允许范围以交易所返回的合约规格为准。[OKX 合约规格接口](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-instruments)

## 2. 四个品种和现有策略

| 合约 | 15 分钟 | 4 小时 | 共用保证金预算 | 名义金额 | 逐仓杠杆 |
| --- | --- | --- | ---: | ---: | ---: |
| `BTC-USDT-SWAP` | EMA 双均线 | 双均线 20/99 | 10 USDT | 30 USDT | 3 倍 |
| `QQQ-USDT-SWAP` | ADX 行情状态切换 | ADX 行情状态切换 | 10 USDT | 30 USDT | 3 倍 |
| `XAU-USDT-SWAP` | Dual Thrust | Dual Thrust | 10 USDT | 30 USDT | 3 倍 |
| `SPY-USDT-SWAP` | 布林通道 | 布林通道 | 10 USDT | 30 USDT | 3 倍 |

15 分钟读取对应的已保存模拟实例参数。BTC 4 小时沿用[已有 BTC 4 小时观察方案](BTC_FORWARD.md)的双均线 20/99 参数，并按本计划的 30 USDT 名义金额单独观察。QQQ、XAU 和 SPY 的 4 小时以项目对应周期的模板参数为起点，核对后冻结。

按「品种 + 周期」记录策略版本、参数、合约规格、折算张数与观察起点，使用对应周期已收盘的 K 线。每组独立累计完整平仓和净收益。参数或执行设置变化后，另开一条观察记录。

## 3. 执行顺序

1. **准备期。** 在模拟盘核对四个合约规格和 3 倍逐仓设置，检查折算张数。在隔离模拟实例跑通部分成交、断线恢复和停止并平仓。每个品种都要能核对交易所持仓、原挂单和剩余仓位。
2. **前向观察。** 两个周期可同时记录信号，模拟下单按同品种逐周期轮换。切换时先停止旧实例，核对交易所空仓且旧挂单已处理，再开启另一个周期。每组模拟执行各自从验收通过后起算，第 60 天回顾，第 90 天正式复核。每组至少记录 50 笔完整平仓，检查交易所已实现净收益、最大回撤和未解决的对账或退出异常。样本不足的组合继续观察。
3. **逐个验证实盘。** 某个品种和周期通过复核后，先验证该组合的一个实例，额度为 10 USDT 保证金、3 倍逐仓。核对启动、首笔成交、停止和平仓，再处理下一个组合。同一品种的 15 分钟与 4 小时分别验收。
4. **每日核对。** 保存各实例的持仓、挂单、成交、已实现净收益、盯市回撤和平仓状态。收益直接取交易所实际账单。遇到行情中断、账单缺失、持仓对不上或停止后仍有留仓，先暂停新开仓，核对真实仓位和委托回执后再处理。

## 4. 记录模板

金额字段是计划值。观察起点、策略参数和折算张数在核对后填写。

```json
{
  "version": "four-instrument-small-account-v2",
  "accountBudgetUsdt": 300,
  "marginPerInstrumentUsdt": 10,
  "unitNotionalUsdt": 30,
  "marginMode": "isolated",
  "leverage": 3,
  "bars": ["15m", "4H"],
  "reviewDays": 90,
  "minClosedTradesPerInstrumentAndBar": 50,
  "instruments": [
    {
      "instId": "BTC-USDT-SWAP",
      "strategies": {
        "15m": {"templateId": "ema-cross"},
        "4H": {"templateId": "double-ma", "parameters": {"fast_window": 20, "slow_window": 99}}
      }
    },
    {"instId": "QQQ-USDT-SWAP", "strategies": {"15m": {"templateId": "adx-regime"}, "4H": {"templateId": "adx-regime"}}},
    {"instId": "XAU-USDT-SWAP", "strategies": {"15m": {"templateId": "dual-thrust"}, "4H": {"templateId": "dual-thrust"}}},
    {"instId": "SPY-USDT-SWAP", "strategies": {"15m": {"templateId": "boll-channel"}, "4H": {"templateId": "boll-channel"}}}
  ]
}
```
