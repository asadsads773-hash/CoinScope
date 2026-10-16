# vn.py 交易工作台模板来源

本目录保存 CoinScope 交易工作台适配使用的上游参考文件。原始项目是 [vnpy/vnpy](https://github.com/vnpy/vnpy)，版权归 Xiaoyou Chen，按 MIT 许可证授权。

## 固定版本

- 上游提交：[`c6e231caf32b7fc97e6459817fff66458cf7e7c4`](https://github.com/vnpy/vnpy/tree/c6e231caf32b7fc97e6459817fff66458cf7e7c4)。
- 获取日期：2026-10-10。
- 原始文件与 SHA-256：[`upstream/manifest.json`](upstream/manifest.json)。
- 完整版权声明和许可条款：[`upstream/LICENSE`](upstream/LICENSE)。保留原文，随这些文件及相应适配代码一并分发。

`upstream/` 的源码按固定提交从官方 raw.githubusercontent.com 下载，保持原始内容；`manifest.json` 记录每个文件的来源 URL、字节数和 SHA-256。更新参考版本时应显式更新提交和清单，不能仅以会变动的 `master` 链接代替。

| 原始文件 | 参考内容 | CoinScope 对应实现 |
| --- | --- | --- |
| `vnpy/trader/constant.py` | 方向、开平、订单类型及委托状态 | Java `paper` 包的方向、类型、状态校验及前端展示 |
| `vnpy/trader/object.py` | `OrderRequest`、`OrderData`、`TradeData`、`PositionData`、`AccountData` | Java `paper` 包的请求、订单、成交、持仓、账户模型 |
| `vnpy/trader/ui/widget.py` | `TradingWidget`、委托/活动/成交/持仓/资金监视器 | Vue `PaperTradingView.vue` 的下单表单、账户和交易记录 |
| `vnpy/trader/ui/mainwindow.py` | 默认交易工作台的区域组织 | Vue `PaperTradingView.vue` 的工作台布局 |
| `LICENSE` | MIT 版权与授权条款 | 上游及适配代码的归属说明 |

## 适配方式

原版是 Python/Qt 桌面交易框架。CoinScope 将其交易工作台组织和数据语义适配到现有 Vue 3 / Spring Boot 项目，模拟成交逻辑由 CoinScope 的 Java 服务实现。保存的 Python 文件只作为源码参考，不会安装依赖、加载或运行原版 `MainEngine`、`EventEngine`、Qt UI 或交易网关。

本目录记录的适配范围是现货模拟账户的市价/限价委托、撤单、成交、持仓和资金记录，没有连接真实交易接口。另已引入真正运行官方 CTA 策略和回测引擎的 Python 量化服务，其原始包与许可独立保存在 [vnpy-cta/](../vnpy-cta/)，回测规则见 [量化策略说明](../../docs/QUANT_STRATEGIES.md)。

实际字段、HTTP 接口、资金处理和已知边界见 [`docs/VNPY_INTEGRATION.md`](../../docs/VNPY_INTEGRATION.md)。
