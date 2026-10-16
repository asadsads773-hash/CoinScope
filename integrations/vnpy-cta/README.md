# 官方 vn.py CTA 源码

这里保存实际运行的官方量化策略源码，区别于 `integrations/vnpy/` 中交易工作台的参考文件。

| 仓库 | 固定提交 | 版本 |
| --- | --- | --- |
| [vnpy/vnpy](https://github.com/vnpy/vnpy) | `c6e231caf32b7fc97e6459817fff66458cf7e7c4` | 4.5.0 |
| [vnpy/vnpy_ctastrategy](https://github.com/vnpy/vnpy_ctastrategy) | `7a8768de9784dda35a7b261a7ade1dbfbff50919` | 1.5.0 |

`runtime/` 的 Python 包保留上游原始内容，在独立 `quant` 容器中通过 `PYTHONPATH` 加载；原始包文件未修改。归档来源、校验值和完整 MIT 许可随目录保存。全部九个策略源码位于 `runtime/vnpy_ctastrategy/strategies/`；`upstream/` 单独保存模板、回测引擎与初版两个示例的参考副本。

CoinScope 的 HTTP 桥接、参数校验、历史预热、已聚合 K 线回调和运行适配位于 `quant/`，不启动 Qt UI，也不加载原版桌面交易网关插件。接入的原版策略为 `DoubleMaStrategy`、`BollChannelStrategy`、`AtrRsiStrategy`、`DualThrustStrategy`、`KingKeltnerStrategy`、`MultiSignalStrategy`、`MultiTimeframeStrategy`、`TestStrategy` 和 `TurtleSignalStrategy`。指标由原版 `ArrayManager` 计算；历史回测使用原版 `BacktestingEngine`，实时策略使用 `EngineType.LIVE`，委托由 Java `OKXDemoGateway` 发往官方模拟盘并按真实回执同步。

多周期与多信号模板需要 1m 输入，由原版生成 5m / 15m 窗口；布林通道也接受直接调用原版 15m 回调的已聚合数据。`TestStrategy` 的原版 `on_bar` 为空，回测将收盘价派生为测试报价，实时路径则传入 OKX 实时报价；该模板需要的涨跌停测试价仍由最新价上下 10% 派生，不表示交易所真实价格限制。历史数据仅用于实时预热，不补发历史交易信号；全部原始策略源文件保持原样。

主页面的官方模拟盘配置、真实账户和启动停止规则见 [实时量化说明](../../docs/QUANT_LIVE_TRADING.md)；保留的历史回测 API、预热、撮合及独立资金模型见 [回测说明](../../docs/QUANT_STRATEGIES.md)。
