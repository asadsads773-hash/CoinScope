# vn.py 交易工作台融合说明

更新：2026-10-11。本文记录 CoinScope 原现货模拟交易的实现和上游归属。`/paper-trading` 已替换为 [BTC 预测工作台](PREDICTION_WORKBENCH.md)；本文的旧账本、接口和原适配源码保留用于兼容及数据保存。

## 上游来源和适配范围

交易工作台参考 [vnpy/vnpy](https://github.com/vnpy/vnpy) 的固定提交 [`c6e231caf32b7fc97e6459817fff66458cf7e7c4`](https://github.com/vnpy/vnpy/tree/c6e231caf32b7fc97e6459817fff66458cf7e7c4)。完整原始文件保存在 [`integrations/vnpy/upstream/`](../integrations/vnpy/upstream/)，来源 URL、SHA-256 和字节数见 [`manifest.json`](../integrations/vnpy/upstream/manifest.json)。下载日期为 2026-10-10。

上游版权归 Xiaoyou Chen，按 MIT 许可证授权。完整版权和许可声明保存在 [`LICENSE`](../integrations/vnpy/upstream/LICENSE)，应随上游文件和相应适配实现一并分发。工作台与交易模型的适配文件头标明来源。

| 上游模板 | 本项目文件 | 实际适配 |
| --- | --- | --- |
| `vnpy/trader/constant.py` | `backend/src/main/java/com/stockvision/paper/PaperModels.java` | 方向、订单类型和状态名称 |
| `vnpy/trader/object.py` | `PaperModels.java` | 委托请求、订单、成交、持仓与资金 DTO |
| `vnpy/trader/ui/widget.py` | `frontend/src/views/PaperTradingView.vue` | 下单表单、委托和成交记录、持仓与资金面板 |
| `vnpy/trader/ui/mainwindow.py` | `PaperTradingView.vue` | 交易工作台的区域组织 |
| 无直接原版实现 | `PaperLedger.java`、`PaperRepository.java`、`PaperTradingService.java` | CoinScope 自己的现货模拟资金处理、数据库持久化和撮合 |

上游是 Python/Qt 桌面框架。本项目保留 Vue 3 / Spring Boot 架构，将 UI 组织和交易数据语义移植到 Java/Vue；原始 Python 文件只作源码参考。运行流程不加载原版 `MainEngine`、`EventEngine`、Qt UI 或交易网关，不安装 vn.py Python 依赖。

CTA 策略模板位于独立项目 [vnpy/vnpy_ctastrategy](https://github.com/vnpy/vnpy_ctastrategy)。本文记录交易工作台与模拟账户的 Java/Vue 适配；另已接入真正运行官方 Python 策略与回测引擎的独立量化服务，规则见 [QUANT_STRATEGIES.md](QUANT_STRATEGIES.md)。量化回测不修改本文的模拟账户，也未接入实盘执行服务。

## 首版交易规则

- 品种仅为 `BTC-USDT`、`ETH-USDT`、`XAUT-USDT` 现货。
- 初始虚拟资金为 `100000 USDT`，成交手续费率为 `0.001`（0.1%）。
- `LONG` 表示买入，`SHORT` 表示卖出现有现货；订单 `offset` 固定 `NONE`，`gatewayName` 固定 `PAPER`。
- 支持 `MARKET` 市价和 `LIMIT` 限价委托。卖出数量不能超过未冻结的持仓，不支持做空、杠杆、保证金或永续合约。
- 成交价格来自后端报价。市价请求不能携带 `price`；限价买入在最新价小于等于委托价时成交，限价卖出在最新价大于等于委托价时成交，按符合条件的最新价成交。
- 每笔成交一次性完成全部数量。没有盘口深度、滑点、流动性检查、部分成交或真实交易网关。

`PaperModels.Status` 保留 `NOTTRADED`、`ALLTRADED`、`CANCELLED`、`REJECTED`。当前挂单为 `NOTTRADED`，成交后为 `ALLTRADED`，撤单后为 `CANCELLED`；参数错误、资金不足或报价不可用会直接返回 HTTP 错误，不建立拒单记录。上游完整活跃状态包括 `SUBMITTING`、`NOTTRADED`、`PARTTRADED`，本轮没有移植异步提交和部分成交状态。

## 报价与后台撮合

提交订单时，`PaperTradingService` 通过现有 `CryptoMarketDataService.getTicker` 获取真实公共行情，再执行虚拟成交；网络请求发生在锁定账户之前，避免持有数据库行锁等待上游。

`PaperMatchingWorker` 在后端启动约 2 秒后开始运行，每次结束后间隔 2 秒再次检查挂单。后台只读取 `crypto_ticker_latest` 的 `last` 与 `ticker_time`，不主动调用外部行情 HTTP 接口。有效报价必须大于零、上游时间不早于当前时间 30 秒，且不超前超过 5 秒。新鲜度按 `ticker_time` 检查，不能以缓存写入时间 `saved_at` 代替。

因此后台任务可在页面关闭后继续检查订单，但成交依赖项目已有流程继续更新报价快照。报价停止更新时，挂单保持等待，直到出现新鲜且满足价格条件的报价。前端保持可见时每 3 秒刷新模拟账户，页面隐藏或卸载后停止账户轮询。

持仓估值也检查报价新鲜度。缺少新鲜报价时，`lastPrice` 为 `null`，该持仓暂以成本计入 `marketValue`，该项浮动盈亏暂为零，账户 `valuationComplete=false`；前端应显示估值待更新，不能将成本代入理解为实时市值。

## 账户和资金处理

浏览器首次使用时生成 UUID，保存在 `localStorage` 的 `coinscope.paper.account-id`。HTTP 请求通过 `X-Paper-Account` 传递该标识。浏览器刷新保留同一虚拟账户；清除本地存储或换浏览器会创建新账户。当前为本机访客账户标识，没有登录认证。

账户、持仓、订单和成交持久化在 MySQL 中。创建首个账户时初始化 100000 USDT。`balance` 表示现金余额，`frozen` 表示待成交买单占用的现金，`available=balance-frozen`；`equity` 为现金余额加持仓估值。

买单先冻结 `委托价 × 数量 + 对应手续费`；市价单使用后端获取的报价计算。卖单先冻结持仓数量。成交和撤单会释放对应冻结值；成交再原子更新现金、成本、持仓、订单状态和成交记录。限价买单按更低价格成交时释放未使用的预留现金。

持仓 `cost` 包含买入手续费，`averagePrice=cost/volume`。卖出按数量比例结转成本，已实现盈亏为卖出净收入减结转成本；完全卖出结转剩余全部成本，避免舍入残值。现金、费用和成本使用 `BigDecimal`，持久化精度为 `DECIMAL(36,18)`。请求价格、数量最多 8 位小数，价格上限 1000000000，数量上限 1000000。

同一账户的操作通过 `paper_account` 行锁串行化，并在 `TransactionTemplate` 事务内更新相关记录。每个账户最多 100 笔未成交挂单。`clientOrderId` 提供提交幂等性：同一账户同一 UUID 与相同参数重复提交返回已有订单；若参数不同则返回 409。重复撤单返回已有撤单结果，已成交订单不能撤回。

## HTTP 接口

所有接口均要求请求头 `X-Paper-Account: <UUID>`。

| 方法与路径 | 输入 | 响应 |
| --- | --- | --- |
| `GET /api/paper-trading/state` | 账户请求头 | `State`：`account`、`positions`、`orders`、`trades`、`symbols`、`feeRate`、`gatewayName`、`orderCount`、`tradeCount` |
| `POST /api/paper-trading/orders` | `OrderRequest` | 单笔 `OrderData` |
| `POST /api/paper-trading/orders/{orderId}/cancel` | 账户请求头及 UUID 路径参数 | 撤单后的 `OrderData` |

市价单示例，`clientOrderId` 应由调用方为新订单生成新的 UUID：

```json
{
  "clientOrderId": "f87909a6-96e5-4c29-ae77-5eecf4c2506b",
  "instId": "BTC-USDT",
  "direction": "LONG",
  "type": "MARKET",
  "volume": 0.001
}
```

限价单使用 `type: "LIMIT"` 并增加正数 `price`。`orderId` 与 `tradeId` 由后端生成。订单价格为提交时确定的委托价，实际成交价格、金额和手续费位于 `TradeData`；`traded` 为累计已成交数量，首版只取零或完整委托数量。

状态最多返回 200 笔订单和最近 200 笔成交，订单优先包含全部未成交挂单；`orderCount`、`tradeCount` 表示数据库中的累计数量。历史记录未提供分页接口。HTTP 400 表示参数错误，404 表示当前账户没有对应订单，409 表示资金、持仓、订单状态或幂等参数冲突，503 表示报价过期或不可用；上游请求失败按现有行情服务的错误处理返回。

## 数据表与代码职责

`PaperSchema` 启动时通过 `CREATE TABLE IF NOT EXISTS` 新建四个独立表，不删除或迁移已有行情和导入数据。

| 表 | 关键字段 / 约束 |
| --- | --- |
| `paper_account` | `account_id` 主键；`balance`、`frozen`、`realized_pnl`、`fees`、`created_at` |
| `paper_position` | `(account_id, inst_id)` 联合主键；`volume`、`frozen`、`cost`；关联账户 |
| `paper_order` | `order_id` 主键；账户内 `client_order_id` 唯一；方向、类型、价格、数量、已成交量、状态、预留现金/数量和创建/更新时间 |
| `paper_trade` | `trade_id` 主键；`order_id` 唯一，保证首版每单只有一次全量成交；价格、数量、成交额、费用、成交时间；关联订单和账户 |

| 文件 | 职责 |
| --- | --- |
| `paper/PaperModels.java` | HTTP DTO 与内部账户、持仓、订单、报价记录 |
| `paper/PaperLedger.java` | 冻结、释放、成交、手续费与成本计算，以及账本不变量检查 |
| `paper/PaperSchema.java` | 独立模拟交易表和索引初始化 |
| `paper/PaperRepository.java` | JDBC 持久化、账户行锁、报价快照与交易记录读取 |
| `paper/PaperTradingService.java` | 校验、幂等、下单、撤单、估值、事务与挂单撮合 |
| `paper/PaperTradingController.java` | `/api/paper-trading` HTTP 入口 |
| `paper/PaperMatchingWorker.java` | 2 秒间隔的后台挂单检查 |
| `frontend/src/stores/paperTrading.js` | 浏览器账户 UUID、状态读取和下单/撤单操作 |
| `frontend/src/composables/usePaperTradingPolling.js` | 可见性和卸载感知的账户状态轮询 |
| `frontend/src/views/PaperTradingView.vue` | 交易工作台 UI |

后端文件均位于 `backend/src/main/java/com/stockvision/` 下。原始参考文件、许可证和文档在 `integrations/vnpy/` 中，不参与 Java/Vue 的构建和运行。

## 验证记录

2026-10-10：后端完整测试 106 项、前端测试 31 项通过，前端生产构建与后端 Docker 构建通过。部署后使用独立模拟账户完成 12 项真实 MySQL 接口检查，覆盖资金与持仓冻结/释放、手续费、账户隔离、幂等与并发买卖。后端重启后，资金、持仓、委托和成交记录与重启前一致。

浏览器验证通过市价买卖、限价撤单、最小合法数量的持仓快捷卖出，以及服务端已成交但响应丢失后的同一委托确认重试；没有重复成交。375px 手机宽度无整体横向溢出。运行证据保存在本地 `output/vnpy-integration/verification.json`，截图在 `output/playwright/`。历史导入仍为 `PAUSED`，进度保持 3,699 页 / 369,900 根。
