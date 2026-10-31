# 量化策略与官方 CTA 模板融合

更新：2026-10-19。本文记录保留的 `/api/quant/backtests` 历史回测 API、全部九个官方 CTA 模板及回测模型。页面 `/quant-strategies` 的主流程为 OKX 官方模拟盘实时执行，配置和运行规则见 [实时量化交易说明](QUANT_LIVE_TRADING.md)。新增的永续合约固定参数时间分段与双倍成本检查见 [稳健性验证](QUANT_ROBUSTNESS.md)。下文的虚拟资金、日权益和 K 线派生测试报价仅属于原历史回测路径。

## 实际运行的源码

量化服务使用 [官方 CTA 模块](https://github.com/vnpy/vnpy_ctastrategy) 的 `CtaTemplate`、`TargetPosTemplate`、全部九个策略类和 `BacktestingEngine`。核心固定提交 `c6e231caf32b7fc97e6459817fff66458cf7e7c4`（4.5.0），CTA 固定提交 `7a8768de9784dda35a7b261a7ade1dbfbff50919`（1.5.0）。原始包与 MIT 许可位于 `integrations/vnpy-cta/runtime/`，上游源码未修改。

独立 Python 容器提供无桌面的运行环境；Spring Boot 负责历史数据读取和 HTTP API。本文的回测请求不提交交易所委托；实时路径由独立适配器执行，未启动原版桌面 UI、机器学习训练或参数优化。

```mermaid
flowchart LR
    UI[Vue 量化策略页面] --> API[Spring Boot /api/quant]
    API --> DATA[已有 K 线分页接口]
    DATA --> DB[(MySQL / ClickHouse)]
    DATA --> OKX[OKX 公共历史行情]
    API --> PY[Python quant 服务]
    PY --> CTA[官方 CTA 策略与 BacktestingEngine]
    CTA --> RESULT[权益 / 回撤 / 成交]
    RESULT --> UI
```

## 数据与预热

使用 BTC-USDT、ETH-USDT、XAUT-USDT 的公共现货价格作为虚拟合约价格序列。可用周期、预热根数和最少输入根数按模板确定：

| 模板 | 原版策略类 | 可用输入周期 | 前置预热根数 | 最少输入根数 |
| --- | --- | --- | --- | --- |
| 双均线 | `DoubleMaStrategy` | 1m / 15m / 1H / 4H | 100 | 300 |
| 布林通道 | `BollChannelStrategy` | 1m / 15m | 1m：1515；15m：100 | 1m：1800；15m：300 |
| ATR 与 RSI | `AtrRsiStrategy` | 1m / 15m / 1H / 4H | 100 | 300 |
| Dual Thrust | `DualThrustStrategy` | 1m / 15m / 1H / 4H | 1m：2880；15m：192；1H / 4H：100 | 1m：3000；15m：400；1H / 4H：300 |
| 肯特纳通道 | `KingKeltnerStrategy` | 1m | 505 | 800 |
| 多信号 | `MultiSignalStrategy` | 1m | 505 | 800 |
| 多周期 | `MultiTimeframeStrategy` | 1m | 1515 | 1800 |
| 委托测试 | `TestStrategy` | 1m / 15m / 1H / 4H | 0 | 300 |
| 海龟信号 | `TurtleSignalStrategy` | 1m / 15m / 1H / 4H | 100 | 300 |

每次最多选择最近 3000 根 K 线；默认双均线为 15m / 1000 根，切换模板时按模板调整可用周期和最少根数。Java 按页优先读数据库，缓存不完整或过旧时通过现有行情接口获取公共数据。仅采用已收盘、时间排序、去重且连续的 K 线；数量不足或缺口返回 422，未填充虚构行情。回测请求不会启动批量历史导入。

预热数据严格早于有效回测开始，不计入回测盈亏；期间原版 `CtaTemplate.trading=False`，不能产生委托。适配器用已取得的数据覆盖原版数据库 `load_bar` 路径，以固定根数预热，不额外读取原版 `load_bar(10)` 或海龟策略 `load_bar(20)` 所要求的外部历史天数。除委托测试外，原版各指标 `ArrayManager` 默认容量均为 100。

布林通道的 1m 输入由原版 `BarGenerator` 合成 15m；15m 输入已经聚合，适配器把实例的 `on_bar` 绑定到原版 `on_15min_bar` 回调。肯特纳通道与多信号内部合成 5m，多周期同时合成 5m 和 15m，因此这三个模板仅接受 1m 输入，避免较粗周期重复聚合或无法触发窗口。505 / 1515 根预热可满足至少 100 根对应窗口。

Dual Thrust 按 UTC 日期切换前一日振幅，沿用原版固定 14:55 退场时间，未改造成加密货币全天交易规则。至少两天的分钟或 15 分钟预热确保已有完整前日高低价，避免将首次初始化的零低价用于有效回测。它虽然创建 `ArrayManager`，实际不使用该数组计算指标。

委托测试原版只有 `on_tick` 执行逻辑，`on_bar` 为空，也不请求预热数据。适配器将每根已收盘 K 线的收盘价派生为一个 `TickData`，并补充用于测试的买卖报价和模拟涨跌停价格，再调用原版 `on_tick`；原版 BAR 撮合仍在后续 K 线上执行。派生报价不是历史 Tick 或真实盘口，结果用于展示市价、限价、全部撤单、停止单四个委托动作。`test_trigger` 为每个动作等待的派生报价数，限制为 1 至 50；至少 300 根输入可让全部动作及完成阶段执行。

## 官方参数默认值

以下类型和默认值来自固定提交的原版策略类；窗口参数需为整数且受 100 根指标数组约束。模板中的 `fixed_size` 原版标注为整数，项目允许正数张数以便虚拟合约演示，但海龟策略仅接受 1 至 100 的整数张数，避免浮点累计持仓影响分批阈值；更小的实际交易规模可用 `size` 合约乘数配置。

| 模板 | 参数与原版默认值 |
| --- | --- |
| 双均线 | `fast_window=10`（int），`slow_window=20`（int） |
| 布林通道 | `boll_window=18`（int），`boll_dev=3.4`（float），`cci_window=10`（int），`atr_window=30`（int），`sl_multiplier=5.2`（float），`fixed_size=1`（int） |
| ATR 与 RSI | `atr_length=22`（int），`atr_ma_length=10`（int），`rsi_length=5`（int），`rsi_entry=16`（int），`trailing_percent=0.8`（float），`fixed_size=1`（int） |
| Dual Thrust | `k1=0.4`（float），`k2=0.6`（float），`fixed_size=1`（int） |
| 肯特纳通道 | `kk_length=11`（int），`kk_dev=1.6`（float），`trailing_percent=0.8`（float），`fixed_size=1`（int） |
| 多信号 | `rsi_window=14`（int），`rsi_level=20`（int），`cci_window=30`（int），`cci_level=10`（int），`fast_window=5`（int），`slow_window=20`（int） |
| 多周期 | `rsi_signal=20`（int），`rsi_window=14`（int），`fast_window=5`（int），`slow_window=20`（int），`fixed_size=1`（int） |
| 委托测试 | `test_trigger=10`（int） |
| 海龟信号 | `entry_window=20`（int），`exit_window=10`（int），`atr_window=20`（int），`fixed_size=1`（int） |

ATR 与 RSI 还要求 `atr_length + atr_ma_length <= 100`，确保 ATR 均值窗口内没有数组预热产生的空值。参数的具体范围及模板周期规则由 `GET /api/quant/templates` 返回。策略源文件和指标、信号、开平仓及止损逻辑保持原样。

## 资金和撮合

这是独立的双向虚拟合约回测模型，可以开多、开空并平仓。`size` 为合约乘数，双均线和委托测试每次交易 1 张，带 `fixed_size` 的模板以该参数控制张数；海龟最多分四批建仓。多信号将 RSI、CCI 和 5m 均线三个信号相加为目标净持仓，范围为 -3 至 3 张，回测调仓使用原版 `TargetPosTemplate` 的净额开仓委托，成交记录的 `OPEN` 不代表始终增加绝对仓位。`capital` 是初始回测资金，不是 `/paper-trading` 的账户余额，两者不会共享订单和资金。

由原版引擎先处理之前的活动限价/停止委托，再执行当前 K 线策略回调；当前收盘价产生的信号在后续 K 线 OHLC 上撮合。首版不模拟盘口流动性、部分成交、保证金、强平或实盘连接。最后未平仓头寸按末日收盘盯市，不强制平仓，故不会额外计入未发生的平仓费用。

OHLC 不包含同一根 K 线内高低价的先后路径，原版撮合规则可能让同根触及双侧的通道停止单均产生成交；肯特纳双边委托和海龟分批委托的结果不能用于推断真实盘口内的执行顺序。

默认资金 100000、手续费率 0.001、滑点 0、合约乘数 1、价格最小跳动 0.01。手续费为成交价格 × 张数 × 合约乘数 × 费率；滑点计入交易成本，单位为报价货币的价格差。`priceTick` 用于官方引擎的委托价格舍入，不改变原始 K 线价格。

日盯市盈亏由官方引擎计算，年度交易日设为 365。适配器将回撤高水位至少设为初始本金，夏普的首日对数收益从初始本金开始计算，避免漏计首日损失。返回的收益率、回撤百分比为百分数（1.2 表示 1.2%），回撤为负数。权益曲线按 UTC 日末展示；不足两天、收益标准差为零或权益非正时，夏普比率返回空值。没有信号时返回零成交与相应提示。结果保存在当前页面内存，未提供回测历史数据库和任务队列。

## 接口与运行

| 接口 | 用途 |
| --- | --- |
| `GET /api/quant/templates` | 官方策略参数默认值、范围、可用周期与源码链接 |
| `POST /api/quant/backtests` | 获取历史数据并执行内置策略回测 |
| `GET http://127.0.0.1:8091/health` | Python 服务健康状态与引擎版本 |

回测请求：

```json
{
  "templateId": "double-ma",
  "instId": "BTC-USDT",
  "bar": "15m",
  "bars": 1000,
  "capital": 100000,
  "rate": 0.001,
  "slippage": 0,
  "size": 1,
  "priceTick": 0.01,
  "parameters": {"fast_window": 10, "slow_window": 20}
}
```

输入严格限制为九种内置模板，不能上传或执行任意 Python。Python 服务一次运行一个回测，忙碌返回 429。Java 对参数及数据问题返回中文 400/422；服务不可用返回 503。`data` 记录有效回测区间、预热根数、来源与提示；`dataRange` 记录全部输入 K 线区间（包含预热）。

在项目根执行 `docker compose up --build` 即可运行五个服务。Python 只映射本机端口 8091，Java 通过 `QUANT_SERVICE_URL=http://quant:8091` 访问；本地独立 Java 启动时默认 `http://localhost:8091`。`quant/Dockerfile` 固定基础镜像摘要，顶层 Python 依赖版本见 `quant/requirements.txt`。

策略行为测试：`docker compose run --rm --no-deps quant python -m unittest discover -s tests -v`。Java 测试使用 `mvn -f backend/pom.xml test`，前端使用 `npm test` 与 `npm run build`。

## 验证记录

2026-10-10 九模板扩展：完整 Java 测试 150 项、前端测试 40 项、真实官方 Python 策略测试 16 项全部通过，共 206 项。Python 测试运行全部九个原始策略类，核对官方参数默认值、独立预热、多周期指标初始化、前日振幅、后续 K 线撮合、未来数据隔离、费用/滑点、跨参数约束及测试模板的四个动作和完成阶段。前端生产构建与 Java/Python Docker 构建均通过。

部署后通过 21 项真实接口检查：全部九个模板用真实 BTC 已收盘连续历史执行，返回实际权益、成交、预热区间和数据来源；核对资金与手续费恒等式，错误参数和周期均返回中文 400。多周期模板在 1800 根的短交易区间内没有成交，扩展为 3000 根的浏览器回测产生 4 笔成交，未为增加成交修改策略或伪造行情。

浏览器验证全部九个分类选项、默认 HTML 表单有效性、ATR 与均线参数联合约束、海龟整数加仓单位、周期矫正和原版委托动作日志。委托测试、多周期、海龟均展示真实接口结果。375px 手机导航和无整页横向溢出检查通过，无页面运行异常。已有模拟账户资金、订单、成交和持仓重启后保持一致，批量导入仍为 PAUSED，进度 3699 页 / 369900 根。

本地完整证据保存在 `output/quant-all-strategies/verification.json`、`api-proof.json`、`ui-proof.json` 以及各模板的 `*-result.json`。最终截图为 `turtle-desktop.png`、`turtle-mobile.png` 和 `test-strategy-desktop.png`；初版双模板证据继续保留在 `output/quant-integration/`。
