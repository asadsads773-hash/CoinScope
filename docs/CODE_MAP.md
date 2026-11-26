# 全部业务代码索引

更新：2026-10-25。源码按职责列出，生成目录 `backend/target`、`frontend/dist`、依赖目录及截图产物不作为业务源码。架构与自动技术面见 [ARCHITECTURE.md](ARCHITECTURE.md)，账号配置见 [LOGIN.md](LOGIN.md)。

## 后端：`backend/src/main/java/com/stockvision/`

| 文件 | 职责 / 主要依赖 |
| --- | --- |
| `CoinScopeApplication.java` | Spring Boot启动和组件扫描；不自动启动历史导入 |
| `common/ApiExceptionHandler.java` | 将 `ResponseStatusException` 转成 ProblemDetail 错误 |
| `auth/AuthController.java`、`AuthSecurityConfiguration.java` | 本站账号密码登录、会话状态、退出、CSRF 校验、业务 API 鉴权及登录失败限流 |
| `auth/AuthStore.java`、`AuthPrincipal.java` | 管理员初始账号、BCrypt 哈希、稳定账户 UUID 和可持久化的登录身份 |
| `auth/AuthDataConfiguration.java` | 独立共享认证数据源和 Spring Session JDBC 表；研究、交易业务库保持独立 |
| `auth/AccountIdentityFilter.java` | 用登录身份覆盖账户请求头，避免客户端伪造账户归属 |
| `config/OkxMarketConfiguration.java` | 公共 RestClient，配置上游域名、连接／读取8秒超时 |
| `crypto/OkxPublicClient.java` | 共享 REST 传输、上游响应code处理，报价／K线／资金费率共用 |
| `crypto/TechnicalOutlook.java`、`TechnicalOutlookController.java`、`TechnicalOutlookService.java`、`TechnicalOutlookCalculator.java` | 兼容自动日线接口与共用 MA50／120、Wilder RSI、MACD、布林带计算；原批量卡片已退出自选页 |
| `crypto/CandleOutlook.java`、`CandleOutlookController.java`、`CandleOutlookService.java` | 单品种按周期和截止时点研判；有界公共历史分页、确认收盘／连续性检查、历史收盘价与窗口、按选择隔离缓存，不读取当前报价或执行策略 |
| `crypto/AdvancedMarketMetrics.java`、`AdvancedMarketMetricsController.java`、`AdvancedMarketMetricsService.java`、`CoinalyzePublicClient.java` | 免费公开跨交易所强平汇总与 BTC 独立 ELR 参考；固定来源 URL、有界响应、取整误差检查、OI／储备比值及数据日校验、分项缓存与失效状态 |
| `crypto/CryptoOpenInterest.java`、`CryptoOpenInterestService.java`、`CryptoOpenInterestController.java` | BTC / ETH 永续公共未平仓合约量 `/api/crypto/{instId}/open-interest`；直接保留 OKX `oi` 张数、`oiCcy` 币数和 `oiUsd` 美元金额，缺失字段为 null；`ts` 为上游数据返回时间，成功数据缓存 10 秒，超过 120 秒或未来超过 5 秒拒绝展示 |
| `crypto/CryptoAnalyticsService.java`、`CryptoAnalyticsController.java` | 公共多空人数比、现货／永续基差、前 20 档 OBI、量额；成交额复用连续 96 根已收盘 15 分钟 K 线的真实成交额与完整性状态 |
| `crypto/CryptoOrderFlowService.java`、`CryptoOrderFlowController.java` | BTC / ETH 现货与永续主动买卖成交量；官方 5 分钟桶按升序计算窗口 CVD，保留币种单位、统计范围与窗口边界，独立成功缓存 60 秒 |
| `crypto/CryptoOptionsMetrics.java`、`CryptoOptionsService.java`、`CryptoOptionsController.java` | BTC / ETH 当前未到期期权 OI 与最近到期近似平值 Call / Put IV；元数据核对覆盖范围，到期时缓存失效，缺失覆盖不返回部分汇总冒充总量 |
| `crypto/CryptoMarketController.java` | HTTP入口；委托报价历史、导入、成交额、资金费率服务 |
| `crypto/CryptoMarketDataService.java` | 品种校验、报价转换、REST保存、历史分页/数据库合并、实时批次校验与入库；不计算预测 |
| `crypto/WatchlistController.java`、`WatchlistRegistry.java` | 登录账户自选身份、跨 localhost 端口共用收藏；按精确品种单项添加／删除、事务行锁和版本号；旧收藏合并迁移保留删除墓碑 |
| `crypto/WatchlistHistoryJobStore.java` | 专用 MySQL `market_watchlist_history_job`：四周期回补／增量游标、写入或更新计数、已存范围、重试状态；最后一个账号移除该品种后停止调度 |
| `crypto/WatchlistHistorySyncService.java` | 独立线程逐页回补自选全部可用 `15m / 1H / 4H / 1D` 历史，校验真实已收盘数据；写入成功后推进断点，完成后追更／停机补齐，不恢复旧暂停批量导入 |
| `storage/MarketHistoryLifecycle.java`、`storage/WatchlistDataPurger.java` | 最后移除自选后的持久清理、交易对写入屏障；精准清理 MySQL 与 ClickHouse，不影响交易记录 |
| `crypto/CryptoTicker.java` | 报价 DTO，包含24h量、币种量、现货成交额 |
| `crypto/Candle.java` | K线 DTO：datetime、OHLC、volume、quoteVolume、confirmed |
| `crypto/CryptoCandleHistory.java` | K线JPA实体、主键生成及DTO转换 |
| `crypto/CryptoCandleHistoryRepository.java` | 旧模式按品种、周期、时间查询；新模式通过 CandleHistoryReader 读取 |
| `crypto/CryptoCandleHistoryWriter.java` | 写入门面；新模式委托 TieredCandleStore，兼容旧 MySQL 模式 |
| `crypto/CryptoTickerSnapshot.java` | 最新报价JPA表定义 |
| `crypto/CryptoTickerSnapshotWriter.java` | 报价批量upsert，按上游时间防止旧报价覆盖 |
| `crypto/CryptoTurnoverService.java` | 最近 96 根连续已收盘 15 分钟 K 线的真实成交额；优先读库、按需补齐、检查窗口完整性与标记缓存 |
| `crypto/FundingRate.java` | 预估资金费率、结算时间、数据时间、缓存状态 DTO；比例值非百分比值 |
| `crypto/CryptoFundingService.java` | 30秒公共费率缓存、观察值入库、失败时回读最新缓存 |
| `crypto/CryptoFundingObservation.java` | 费率观察JPA实体；区分 observed_at 与 funding_time |
| `crypto/CryptoFundingObservationRepository.java` | 观察值持久化与按时间查询最新记录 |
| `crypto/CryptoHistoryImportService.java` | BTC/ETH 现货 22 个运行周期；单线程手动断点导入、重试／关机中断；保留停用周期的既有断点 |
| `crypto/CryptoHistoryImportProgress.java` | 导入游标、页数、条数和完成状态实体 |
| `crypto/CryptoHistoryImportProgressRepository.java` | 导入进度保存与读取 |
| `crypto/CryptoHistoryImportStatus.java` | 导入状态响应 DTO；重启后根据进度显示暂停 |
| `crypto/CryptoInstrument.java` | 旧的品种实体，当前无业务读写调用，保留表兼容 |
| `crypto/CryptoInstrumentRepository.java` | 对应旧实体Repository，当前未注入业务服务 |

旧品种实体仍可由Hibernate建表，但不承担实际交易对发现或自选管理。

## 旧模拟交易兼容：`backend/src/main/java/com/stockvision/paper/`

| 文件 | 职责 |
| --- | --- |
| `PaperModels.java` | 适配 vn.py 的委托、订单、成交、账户与持仓模型 |
| `PaperLedger.java` | BigDecimal 资金冻结、释放、费用、成本结转与盈亏计算 |
| `PaperSchema.java` | 初始化独立模拟账户、持仓、订单和成交表 |
| `PaperRepository.java` | JDBC 持久化、账户行锁和报价快照读取 |
| `PaperTradingService.java` | 账户隔离、输入校验、幂等下单、撤单、估值与撮合事务 |
| `PaperTradingController.java` | 模拟账户查询、委托和撤单 HTTP 接口 |
| `PaperMatchingWorker.java` | 每 2 秒使用有效报价快照检查挂单 |

原始参考模板和 MIT 许可证保存在 `integrations/vnpy/upstream/`，适配规则见 [VNPY_INTEGRATION.md](VNPY_INTEGRATION.md)。

## 保留的 BTC 研究模块：`backend/src/main/java/com/stockvision/prediction/` 与 `ml-service/`

| 文件 | 职责 |
| --- | --- |
| `PredictionModels.java` | 规则版本、模型、任务、预测与数据状态 DTO |
| `PredictionSchema.java` | 添加独立规则、模型、任务、预测和回测记录表；保留原表 |
| `PredictionRepository.java` | JDBC 访客隔离、不可变配置、任务／结果持久化和后验结果更新 |
| `PredictionCandles.java` | 固定 BTC 永续小时线显式有界同步，复用冷热存储；闭合、数值、连续性与新鲜度校验 |
| `PredictionClient.java` | 内部 FastAPI 健康、参数校验、训练、预测和回测调用及错误转换 |
| `PredictionService.java` | 队列准入、模型版本兼容、结果校验、任务执行及预测后验分类 |
| `PredictionController.java` | `/api/prediction/*` 浏览器接口 |
| `PredictionWorker.java` | 独立执行线程；不会用训练任务占住行情／交易共享调度线程 |
| `ml-service/config.py` | 严格规则参数边界、默认值和配置指纹 |
| `ml-service/features.py` | 闭合小时线校验、因果特征、未来标签和时间隔离划分 |
| `ml-service/engine.py` | HGB 留出评估、当前模型注册、规则解释和独立样本外成本回测 |
| `ml-service/server.py` | FastAPI 内部接口，4 MiB 请求限制及单计算任务控制 |
| `ml-service/Dockerfile`、`requirements.txt` | Python 3.13 依赖、非 root 服务及模型卷目录 |
| `ml-service/tests/test_prediction.py` | 因果特征／未知标签、时间隔离、模型兼容、回测撮合费用与 HTTP 边界检查 |

原页面源码和结果保留，当前入口已简化为自选技术面；研究服务由 `research` profile 显式启动。原使用口径见 [PREDICTION_WORKBENCH.md](PREDICTION_WORKBENCH.md)。

## 金十快讯后端

源码位于 `backend/src/main/java/com/stockvision/jin10/`。

| 文件 | 职责 |
| --- | --- |
| `Jin10FlashProtocol.java`、`Jin10Binary.java` | 解析公开快讯 WebSocket 的登录、心跳、历史列表与快讯消息 |
| `Jin10NewsService.java`、`Jin10NewsFeed.java` | 连接与重连、列表合并、正文整理及 SSE 订阅 |
| `Jin10NewsController.java` | 登录后可读的快讯快照和 SSE 接口 |

## 量化策略：`backend/src/main/java/com/stockvision/quant/` 与 `quant/`

实盘配置、共享模拟盘与杠杆限制按线上运行包记录。

| 文件 | 职责 |
| --- | --- |
| `QuantBacktestRequest.java` | 内置模板、周期、策略参数和回测成本边界校验 |
| `QuantResearchService.java`、`QuantResearchController.java` | 合法 USDT 永续只读策略研究桥接；300 根新鲜收盘行情、配对对齐、主动成交与费率分项检查；非 BTC／ETH 配对标注 unsupported，P0/P1 用自身 K 线独立计算 |
| `QuantServiceConfiguration.java` | Python 服务 URL 与连接/读取超时 |
| `QuantServiceClient.java` | 内部模板、回测、实时 start / step / ack / stop 调用和错误转换 |
| `QuantTradingService.java` | 历史分页、排序去重和连续性检查；回测结果来源范围及实时永续预热／新增已收盘 K 线 |
| `QuantTradingController.java` | `/api/quant/templates` 和 `/api/quant/backtests` |
| `QuantRobustnessRequest.java`、`QuantRobustnessService.java`、`QuantRobustnessController.java` | `/api/quant/robustness` 固定参数时间分段研究；输入早拒绝、公开合约规格与真实 SWAP 行情，不读取账户或发送交易 |
| `OKXDemoGateway.java`、`OkxTradingGateway.java` | 模拟盘和实盘的分环境认证、合约规格、账户、杠杆读写及逐仓限价委托 |
| `QuantRealAccountController.java`、`QuantRealExecutionController.java` | 主账号实盘账户只读接口及固定预设的执行入口 |
| `QuantLiveRequest.java` | 实时模板参数、USDT 永续规格、名义金额和逐仓杠杆边界 |
| `QuantLiveModels.java` | 实时实例、归属记录和账户快照的 API 模型 |
| `QuantLiveSchema.java` | `quant_live_session`、`quant_live_order` 建表、实例活动键及订单意图兼容迁移 |
| `QuantLiveRepository.java` | 实例状态、运行变量、客户端 UUID 委托归属、真实订单状态和重启清理标记 |
| `QuantLiveService.java` | 预热、账户与策略账本核对、逐笔开仓杠杆检查、委托执行及重启恢复 |
| `QuantLivePortfolio.java` | 按实例持久成交的虚拟仓位、同合约合并净仓对账、独立快照、平仓预留及持久化下单路由 |
| `QuantLiveController.java` | `/api/quant/live/state`、`/sessions`、`/sessions/{sessionId}/stop` 与只读单合约 `/instruments/{instId}` 实际规格 |
| `QuantLiveWorker.java` | 独立于页面的后台轮询，每轮完成后等待 5 秒，持续执行与停止清理 |
| `quant/runner.py` | 六个官方模板与五个自定义模板注册、参数与优先级、按模板预热、调用官方回测引擎和结果序列化 |
| `quant/robustness.py` | 按实时数量规则执行的全区间及三段回测；逐成交基础/双倍成本、末仓退出储备、从本金开始的日末回撤与输入摘要 |
| `quant/live.py` | CTA LIVE 引擎接口、已收盘信号去重、本地停止单、真实累计成交回调；自定义动态数量向下取整与精确平仓 |
| `quant/indicators.py`、`quant/strategies.py` | 因果 ADX、TSMOM、Z-Score、Supertrend、Squeeze 与共享波动率目标仓位缩放；独立自定义 CTA 模板 |
| `quant/research.py` | 只读候选信号与 P2 订单流、费率、同步配对价差；样本外残差与数据充分性检查，不调用执行注册表 |
| `quant/server.py` | 有大小限制和并发限制的内部 HTTP 服务 |
| `quant/Dockerfile`、`requirements.txt` | 固定 Python 镜像与无桌面依赖版本 |
| `quant/tests/test_runner.py` | 当前支持的策略运行、预热、成交、费用、未来数据隔离、委托测试动作及退役输入校验 |
| `quant/tests/test_extended_strategies.py`、`test_research.py` | 自定义策略状态、因果性、仓位与执行顺序；研究窗口、缺失数据与配对拟合样本外检查 |

官方 CTA 源码和 MIT 许可位于 `integrations/vnpy-cta/runtime/`。实时规则与验证记录见 [量化交易说明](QUANT_LIVE_TRADING.md)，历史回测 API 见 [回测说明](QUANT_STRATEGIES.md)。网关签名和委托回执测试位于 `backend/src/test/java/com/stockvision/quant/OKXDemoGatewayTest.java`。

## 分层存储：`backend/src/main/java/com/stockvision/storage/`

| 文件 | 职责 |
| --- | --- |
| `MarketStorageSchema.java` | 创建 MySQL 新表、周期字典、加法迁移、字段及条数核对、向前扩展分区 |
| `StoredCandle.java` | 数值内部模型、Decimal 转换、状态与版本 |
| `TieredCandleStore.java` | 统一冷热读取、数字目录、写入行锁、版本分配及 outbox 事务 |
| `ClickHouseCandleClient.java` | HTTP JSONEachRow 批量归档、FINAL 读取、归档回读核对 |
| `CandleArchiveWorker.java` | 持久归档重试、验证后清理超龄热层、向前扩展分区、归档状态 |
| `CandleHistoryReader.java` | 兼容现有历史分页与量额读取，按配置选择存储实现 |
| `MarketStorageController.java` | 存储状态 GET /api/crypto/storage/status |

数据库 SQL 位于 `backend/src/main/resources/storage/`。

## 前端：`frontend/src/`

### 入口与页面

| 文件 | 职责 |
| --- | --- |
| `main.js` | 创建Vue应用，注册Pinia和Router，引入全局样式 |
| `App.vue` | 页面外壳、导航、全局搜索、访客入口、保存异常提示 |
| `router/index.js` | 总览、详情、自选、市场研究、市场资讯、量化与个人中心路由 |
| `style.css` | 全局交易工作台布局、排版、响应式样式、图表、统计量和状态提示 |
| `views/DashboardView.vue` | BTC/QQQ/黄金概览、当前品种切换、价格图、24h量额、永续费率、榜单与自选快捷入口 |
| `views/NewsView.vue`、`components/MarketNews.vue` | 独立市场资讯页和首页快讯，使用 SSE 更新列表和完整正文 |
| `views/CryptoDetailView.vue` | 单品种详情、市场切换、K 线点击研判、周期／历史时点 URL 同步、自选操作；BTC / ETH 公开指标，现货与永续主动成交分别读取 |
| `views/WatchlistView.vue` | 现货／永续自选独立显示与管理；精确交易代码添加／删除和详情链接；四周期自动入库概览、写入／更新计数、回补范围和失败重试状态，每 15 秒刷新 |
| `views/MarketResearchView.vue`、`.css` | 独立只读市场研究页，自选永续及现货对应合约选择、品种／周期 URL 同步；策略研究和公开指标按实际覆盖展示 |
| `views/PaperTradingView.vue` | 旧模拟现货工作台源码，保留兼容，不再作为路由入口 |
| `views/PredictionWorkbenchView.vue` | 保留的原 BTC 研究工作台源码，当前没有路由入口 |
| `components/PredictionMarketChart.vue` | 真实小时 K 线、EMA 与合约成交量图 |
| `components/PredictionEquityChart.vue` | 实际回测权益、持有基准与回撤图 |
| `views/QuantStrategiesView.vue`、`utils/quantTuning.js` | 模拟盘模板、行情微调、合约校验和共享实例管理 |
| `views/QuantRealView.vue`、`components/QuantRealExecutionPanel.vue` | 主账号实盘固定预设、启动确认和实例管理 |
| `components/StrategyResearchPanel.vue`、`.css`、`composables/useStrategyResearch.js`、`utils/strategyResearch.js` | 通用 USDT 永续 ADX、P0/P1 与风险诊断、P2 研究和数据检查；只读轮询和迟到保护；不支持的 P2 必须值为空且不执行，仍保留可用 P0/P1 |
| `components/QuantMarketMetrics.vue`、`.css`、`composables/useQuantMarketMetrics.js`、`utils/quantMarketMetrics.js` | OI、资金费率、主动成交 / CVD、基差、盘口、量额、期权统一面板；分项刷新、范围映射与迟到保护；未适配品种显示覆盖范围，不代用其他品种数值 |
| `components/OrderFlowChart.vue` | 5 分钟成交差额柱图与窗口 CVD 曲线；币种单位、北京时间提示、尺寸自适应与图表释放 |
| `components/AdvancedMarketMetrics.vue`、`composables/useAdvancedMarketMetrics.js`、`utils/advancedMarketMetrics.js` | BTC 杠杆参考及覆盖市场 24H 强平卡片；来源链接、日期、输入、范围、延迟／失败与独立只读刷新 |
| `components/QuantLiquidations.vue`、`composables/useLiquidations.js`、`utils/liquidations.js` | 公共强平频道确认订阅、心跳、重连；按品种过滤、时间排序、去重、限量保留部分推送样本，不计算完整强平总量 |
| `components/QuantEquityChart.vue` | 保留的历史回测日权益／回撤组件，当前实时主流程不使用 |
| `utils/quantBacktest.js` | 模板公共参数及原回测规则验证、周期约束和旧回测 payload |
| `utils/quantLive.js` | 实时合约规格、策略单位数量、API payload 和空值显示的工具函数 |
| `views/WorkspaceView.vue` | 个人中心和当前登录账号说明 |

### 组件

| 文件 | 职责 |
| --- | --- |
| `components/MarketChart.vue` | ECharts 蜡烛图＋量／额柱状图、周期及历史范围、游标分页、保留缩放、实时价格叠加；详情可点击正式已收盘 K 线并发出实际周期／收盘时点 |
| `components/MarketActivity.vue` | 总览与详情共用的量额／预估费率／结算统计，显示窗口口径及缓存状态 |
| `components/QuoteTable.vue` | 可排序报价列表、现货量与合约张数、成交额、永续费率、详情链接、自选移除 |
| `components/InstrumentTypeSwitch.vue` | 根据已核验的市场品种展示现货／永续切换；黄金实际代码说明 |
| `components/TechnicalOutlookCard.vue` | 保留的兼容技术面卡片组件，当前自选页不使用 |
| `components/CandleOutlookPanel.vue`、`.css` | 单品种研判周期／北京时间表单、行情倾向、历史收盘价、实际窗口趋势、指标、缺失与重试状态 |
| `components/AppIcon.vue` | 统一图标名字，包装 `@element-plus/icons-vue` 的SVG组件 |

### 状态、采集与工具

| 文件 | 职责 |
| --- | --- |
| `stores/market.js` | Pinia 行情与自选：旧 localStorage 合并迁移、Cookie 服务端同步、逐品种持久待提交队列；修改先读最新存储、防旧标签页覆盖和迟到读取；失败保留收藏，focus／storage／可见性刷新，保存历史任务状态 |
| `stores/paperTrading.js` | 模拟账户 UUID、读写接口、过期读取保护与委托操作状态 |
| `stores/prediction.js` | 预测状态与操作、访客请求头、刷新中断保护、任务受理及模型版本核对 |
| `utils/prediction.js` | 默认规则、显示格式、模型筛选和预测／回测图表数据处理 |
| `composables/usePaperTradingPolling.js` | 模拟账户 3 秒前台轮询，隐藏或卸载时停止 |
| `composables/useTickerPolling.js` | public WebSocket报价、200ms页面合并、REST兜底、心跳重连、页面生命周期；挂载K线和统计采集 |
| `composables/useTechnicalOutlooks.js` | 保留的旧批量日线读取逻辑，当前自选页不调用 |
| `composables/useCandleOutlook.js`、`utils/candleOutlook.js` | 当前品种／周期／时点读取、北京时间转换、无未来数据响应校验、取消旧请求；历史选择不轮询，最新选择每分钟更新 |
| `utils/candleSelection.js` | 根据实际 K 线周期将开盘时间转换为研判收盘时点，拒绝临时／未收盘 K 线及非蜡烛图事件 |
| `composables/useCandleArchive.js` | business WebSocket 原始 K 线（15m / 1H / 4H / 1W）、保存队列、15 秒 REST 兜底、取消过期请求 |
| `composables/useMarketMetrics.js` | 当前永续品种的资金费率30秒／成交额60秒独立请求、切换取消、可见性生命周期、单请求去重 |
| `utils/streamArchive.js` | 跨组件共享保存队列，合并报价和每桶K线、成功确认、失败退避、全局保存错误 |
| `utils/instruments.js` | 品种规范化、概览列表、现货／永续映射、黄金代码、名称／单位、SOL/XRP禁用规则 |
| `utils/watchlistMarkets.js` | 按实际市场筛选已保存的精确代码；产生添加候选后由公开品种目录核验；切换时不合并或生成另一市场收藏 |
| `utils/researchInstruments.js`、`composables/useWatchlistPerpetuals.js` | 研究／量化只从账号自选派生候选并去重；只显示目录确认开放的 USDT 永续，XAUT 现货可映射 XAU，不新增合约收藏 |
| `components/QuantRobustnessPanel.vue`、`composables/useQuantRobustness.js`、`utils/quantRobustness.js` | 固定参数分段/双倍成本研究面板；独立于账户连接，校验结果身份与参数，切换取消并清除旧证据 |
| `utils/format.js` | 价格、涨跌、时间、量额和资金费率显示格式 |
| `utils/api.js` | Axios `/api`客户端，默认12秒超时；成交额首次补齐请求单独60秒 |

## 配置与运行文件

| 文件 | 职责 |
| --- | --- |
| `compose.yaml` | 默认 MySQL／ClickHouse／quant／backend／frontend 五容器；ML 为可选 research profile；端口、环境变量、持久卷与依赖关系 |
| `compose.market-research.yaml` | 独立公开研究／自选 API、计算服务和 MySQL `market_research` 持久卷；ClickHouse `coinscope_watchlist` 分层历史、四周期自动入库；可选 5174 预览，无交易凭据，重启不影响原交易后端 |
| `.env.example` | 本地环境变量模板；运行用`.env`，不在文档复制实际凭据 |
| `.gitignore` | 环境、依赖与构建产物忽略规则；当前工作目录未初始化Git仓库 |
| `backend/pom.xml` | Spring Boot3.5.16、Java21、Web／JPA／MySQL／校验／Actuator依赖和JAR构建 |
| `backend/src/main/resources/application.yml` | 端口、数据源、Hibernate更新、Jackson、健康检查、上游域名和超时 |
| `backend/Dockerfile` | Maven构建阶段与Java21运行阶段 |
| `backend/Dockerfile.runtime` | 将已有JAR包装为Java21运行镜像，供离线构建使用 |
| `frontend/package.json` | Vue／Pinia／Router／Axios／ECharts、Vite开发和构建命令 |
| `frontend/package-lock.json` | 锁定依赖版本；图标包被AppIcon使用，Element Plus主组件库目前未在入口注册 |
| `frontend/vite.config.js` | Vue 插件、构建分包；自选／研究／公开指标／历史读取与正式账户／交易按路径分别代理，public/business WebSocket 同源代理 |
| `frontend/Dockerfile` | Node24容器内安装依赖并运行Vite开发服务 |
| `frontend/index.html` | 页面入口、标题与图标 |
| `frontend/public/favicon.svg` | 站点图标 |
| `README.md` | 启动、接口与功能简述 |
| `docs/ARCHITECTURE.md` | 当前部署／数据流／存储／API、自选技术面与保留的研究模块 |
| `docs/TECHNICAL_OUTLOOK.md` | 自选自动技术面、指标口径、数据新鲜度和异常展示 |
| `docs/PREDICTION_WORKBENCH.md` | 保留的原研究模块流程、时间划分、交易成本、模型与接口约定 |
| `docs/DATABASE_DESIGN.md` | 数万个品种容量、SQL、冷热生命周期、迁移与未来集群 |
| `docs/STORAGE_MIGRATION_2026-10-08.md` | 本次已有 K 线迁移条数、状态与部署记录 |
| `docs/CODE_MAP.md` | 本文，全部业务源码职责索引 |

## 本次整理的边界

- 提取共享 `OkxPublicClient`，资金费率和成交额各自独立Service；新预测模块可以拥有自己的Controller／Service／Worker。
- 统一量额和费率格式、复用 `MarketActivity`；价格高频更新与较慢统计请求解耦。
- K线补存成交额和收盘标记，统一REST与实时写入条件，后续训练可明确筛掉未知／未收盘数据。
- 历史实体与包名保留以兼容已有表、数据和启动方式；既有分钟数据与暂停导入断点不因退役周期而删除。自选另有四周期历史任务及独立研究冷热库，累计处理计数不等于唯一记录总数。BTC 预测通过独立 Python 服务接入。

自选相关回归测试位于 `frontend/tests/watchlistMarkets.test.mjs`、`watchlistSync.test.mjs`、`researchInstruments.test.mjs` 与 `strategyResearch.test.mjs`，覆盖旧标签页覆盖、跨入口合并／删除标记、断网重试、迟到读取、现货永续独立和未覆盖研究项。
