# CoinScope 架构与技术面分析

共享模拟盘、实盘量化和杠杆规则以下按线上运行包说明。源码构建所用的配置见 [项目说明](../README.md#快速启动)。

更新：2026-10-14。本文按当前源代码编写；自选品种在详情页按周期和历史时点计算技术面，市场研究有独立页面，原模型工作台收起。逐文件职责见 [CODE_MAP.md](CODE_MAP.md)。数万个品种的容量、分层结构与迁移见 [DATABASE_DESIGN.md](DATABASE_DESIGN.md)。

## 1. 当前部署

全部在本机 Docker Desktop / Compose 中运行，没有云端部署。

| 部分 | 技术与运行方式 | 本机入口 | 存储 |
| --- | --- | --- | --- |
| 页面 | Vue 3、Pinia、Vue Router、ECharts；浏览器执行 Vue | `http://localhost:5173`；可选预览 5174 | 账号密码登录，以 HttpOnly Cookie 维持会话；自选按登录账号持久化到研究库，localStorage 按账号保留失败重试队列 |
| 前端容器 | Node 24 + Vite 开发服务器，源码挂载到 `/app` | 5173 | `frontend-node-modules` 依赖卷 |
| 后端容器 | Java 21、Spring Boot 3.5.16、Spring MVC、Spring Data JPA、JdbcTemplate | 8080 | K 线写入 MySQL 并归档到 ClickHouse |
| 量化容器 | Python 3.13、官方 vn.py 4.5.0 / CTA 1.5.0，无桌面实时策略及回测 | 仅本机 8091，由 Java 调用 | 实时实例状态及委托归属由 Java 写 MySQL；回测独立返回结果 |
| 可选研究容器 | `research` profile；Python 3.13、FastAPI、scikit-learn HGB | 仅 Compose 网络 8000，由 Java 调用；普通启动不依赖 | `prediction-models` 模型卷；原记录和任务由 Java 写 MySQL |
| 数据库容器 | MySQL 8.4 | 宿主机 3307，容器内 3306 | `mysql-data` 持久卷 |
| 历史数据库容器 | ClickHouse 25.8.33.6 | 仅本机 8123 | `clickhouse-data` 与日志持久卷 |
| 独立市场研究服务 | 独立 Java API、Python 计算服务，无模拟盘凭据 | API 仅本机 8180；前端按接口分流 | 专用 MySQL `market_research`；同一 ClickHouse 服务中的独立 `coinscope_watchlist` 库 |
| 上游 | OKX V5 公共行情与私有交易 REST，金十公开快讯 WebSocket | 公开行情、资讯、模拟盘与实盘交易 | 私有交易分账户配置，凭据由 Java 后端读取 |

当前前端服务是 Vite 开发服务；`npm run build` 会生成 `frontend/dist`，Compose 尚未用 Nginx 等静态服务部署该产物。后端数据库默认仍叫 `stockvision`，Java 包名仍为 `com.stockvision`，产品名为 CoinScope。

`compose.market-research.yaml` 管理独立市场研究与自选历史服务，使用自己的 MySQL 卷和 ClickHouse 数据库。前端将自选、研究、公开指标及历史读取转发到该服务；模拟账户状态与策略启动、停止仍转发到原交易后台。升级研究服务不需要重启运行中的交易后台。首次部署与代理配置见 [QUANT_MARKET_METRICS.md](QUANT_MARKET_METRICS.md)。

```mermaid
flowchart LR
    B[浏览器 Vue / Pinia / ECharts]
    subgraph LOCAL[本机 Docker Compose]
        V[Vite 前端容器 :5173]
        A[Spring Boot 后端容器 :8080]
        CTA[Python quant 官方 CTA 策略 :8091]
        ML[可选 research: Python ML :8000]
        A <-->|闭合行情快照 / 模型结果| ML
        A -->|预热 / 行情 / 实际回执| CTA
        CTA -->|委托 / 撤单意图| A
        D[(MySQL 容器 :3306)]
        P[(mysql-data 持久卷)]
        V -->|/api HTTP 代理| A
        A -->|查询 / 去重保存| D
        D --- P
        H[(ClickHouse 长期历史)]
        A -->|已收盘 K线归档 / 历史读取| H
        RA[独立研究 API :8180]
        RC[独立研究 Python 计算服务]
        RD[(专用 MySQL market_research)]
        RH[(ClickHouse coinscope_watchlist)]
        V -->|自选 / 研究 / 历史读取| RA
        RA -->|账号收藏 / 四周期断点 / 热层| RD
        RA -->|已收盘归档 / 历史读取| RH
        RA -->|只读研究计算| RC
    end
    R[OKX 公共 REST]
    DEMO[OKX 官方模拟盘 REST]
    REAL[OKX 官方实盘 REST]
    FLASH[金十公开快讯 WebSocket]
    W[OKX 公共 / business WebSocket]
    V -->|页面资源| B
    B -->|读取行情 / 分页 / 保存推送| V
    B <-->|同源 WebSocket| V
    V <-->|tickers / candle 推送| W
    A -->|报价 / K线 / 资金费率| R
    RA -->|公开指标 / 自选历史回补与追更| R
    A <-->|固定模拟认证 / 实际委托与成交| DEMO
    A <-->|独立实盘认证 / 委托与成交| REAL
    FLASH -->|公开快讯推送| A
    A -->|已认证 SSE| V
    V -->|快讯首屏和后续快照| B
```

WebSocket 数据在浏览器内更新实时图表。服务端通过 OKX REST 保存报价及 K 线，自选历史任务在后台补齐历史和跟进新收盘数据。

## 2. 品种与功能边界

| 概览品种 | 现货 | 永续 |
| --- | --- | --- |
| BTC | `BTC-USDT` | `BTC-USDT-SWAP` |
| QQQ | `QQQ-USDT`，仅在目录确认开放时显示入口 | `QQQ-USDT-SWAP`，纳指 ETF 合约 |
| 黄金 | `XAUT-USDT`，黄金代币 | `XAU-USDT-SWAP`，黄金永续 |

现货与永续以实际 `instId` 分开查询、保存和绘图。详情、切换按钮和自选添加通过 `GET /api/crypto/instrument-availability?instIds=...`（已登录，最多 32 个精确代码），按 OKX 公共目录判断 `available`、`missing`、`inactive` 或 `unavailable`；目录短暂失败不会被解释成品种未上架。QQQ 合约并非纳斯达克指数现货；XAUT 现货与 XAU 永续也不能拼接成一条训练价格序列。SOL、XRP 已停用。

已实现：行情概览、自选／详情、现货永续切换、实时价格、K 线分页与数据库回读、自动入库、成交量／成交额、资金费率、断点历史导入，以及现货模拟账户、虚拟委托／撤单、成交、持仓与盈亏。

独立行情列表页已移除，`/markets` 重定向到总览 `/`；单品种详情保留 `/markets/:instId`，详情返回入口和禁用品种拦截均指向总览。总览、自选和详情继续共用后端行情接口。

自选页 `/watchlist` 分开管理现货与永续，点击品种进入详情，按所选周期和截止日期查看 MA50／MA120、RSI14、MACD、布林带与行情倾向。默认最新已收盘日线，也可点击正式 K 线选择收盘时点；列表不再批量展示研判。无需模型训练；`/paper-trading` 跳转到自选页。旧模型工作台源码及结果、虚拟现货账本和 API 保留，不迁移或删除历史账户与成交；原适配归属见 [VNPY_INTEGRATION.md](VNPY_INTEGRATION.md)。

收藏归属由服务端登录账号确定，同一浏览器访问 localhost 的 5173／5174 共用 HttpOnly、SameSite=Lax 登录 Cookie。主后端和独立研究后端通过共享认证数据库读取相同用户与 Spring Session JDBC 会话。按精确 `instId` 添加／删除，现货与永续互不联删；服务端删除标记避免旧标签页复活删除项。失败时按账号保留本地收藏与逐品种待提交操作，恢复后重试；迟到读取不能覆盖刚完成的修改。配置和接口见 [登录模块](LOGIN.md)。

市场研究与量化策略的选项随当前账号自选更新，只显示经目录确认开放的 USDT 永续。现货自选可提供经核验的永续候选，不自动建立合约收藏；URL、默认品种和已有实例不向新建列表补入非自选品种，移出自选也不会停止已有实例。P0/P1 使用实际合约 K 线；BTC／ETH 配对模型和高级指标按实际覆盖范围展示。模拟启动仍需核对所选合约规格与模拟盘条件。

模拟盘量化页 `/quant-strategies` 提供 vn.py CTA 和项目自定义模板。运行周期由各模板限定为 `15m / 1H / 4H` 中的可用周期。实盘量化页 `/quant-real` 供主账号启动固定预设。两套执行链路分开使用交易所凭据、策略实例和委托账本。Java 发起私有账户读取与委托，Python 用 `EngineType.LIVE` 处理已收盘 K 线、实时行情和交易所回执。配置与生命周期见 [量化交易说明](QUANT_LIVE_TRADING.md)。

原 `BacktestingEngine` 与 `/api/quant/backtests` 历史回测接口继续保留，资金模型和结果独立于 OKX 模拟账户；规则见 [QUANT_STRATEGIES.md](QUANT_STRATEGIES.md)。

量化页独立的 `/api/quant/robustness` 使用真实 SWAP 历史和公开合约规格，对当前固定参数检查全区间、连续三段和双倍交易成本。它不读取账户或调用实时策略注册表，复用历史读取及官方撮合，并按实时适配器数量约束处理合约单位。结果包括末仓退出成本和从初始本金开始的日末回撤，方法及限制见 [QUANT_ROBUSTNESS.md](QUANT_ROBUSTNESS.md)。

主账号和访客使用 BCrypt 密码哈希、Cookie 会话及 CSRF 校验。访客可以查看市场资讯并操作共享模拟盘，实盘由主账号管理。预测服务提供独立的研究结果。

## 3. 代码分层与数据流

```mermaid
flowchart TD
    UI[Dashboard / Detail / Watchlist]
    P[useTickerPolling: 价格推送与 REST 兜底]
    C[useCandleArchive: 四种周期正式 K线]
    M[useMarketMetrics: 成交额与资金费率]
    S[Pinia market store]
    CT[CryptoMarketController]
    MD[CryptoMarketDataService: 报价 / 历史分页 / 兼容请求校验]
    T[CryptoTurnoverService: 分钟成交额汇总]
    F[CryptoFundingService: 资金费率与缓存]
    I[CryptoHistoryImportService: 手动断点导入]
    O[OkxPublicClient: 公共 REST 与统一错误处理]
    DB[(MySQL 热层和元数据 / ClickHouse 历史)]
    WC[WatchlistController / Registry: 精确品种收藏]
    WH[WatchlistHistorySyncService: 四周期后台回补与追更]
    WD[(独立研究 MySQL / ClickHouse)]
    UI --> P
    P --> C
    P --> M
    P --> S
    C --> S
    M --> S
    P -->|REST 报价快照| CT
    C -->|REST 行情兜底| CT
    UI -->|K线 HTTP 分页| CT
    M --> CT
    CT --> MD
    CT --> T
    CT --> F
    CT -->|手动启动 / 状态| I
    I --> MD
    MD --> O
    T --> O
    F --> O
    MD --> DB
    T --> DB
    F --> DB
    I -->|保存游标| DB
    UI -->|Cookie 自选 / 单项修改| WC
    WC -->|收藏与删除墓碑 / 任务建立| WD
    WD -->|仍被收藏的品种 / 持久游标| WH
    WH -->|公开历史分页| O
    WH -->|先写行情再推进断点| WD
```

### 实时报价

1. 公共 WebSocket 订阅当前页面品种的 `tickers`，200 ms 合并一次，页面最多更新 5 次/秒。
2. 行情接通后每 30 秒经后端补读 OKX REST 报价，服务端按行情时间更新 `crypto_ticker_latest`。
3. WebSocket 未收到有效报价时每 5 秒读取 REST，已有请求未完成时跳过。
4. 最新报价表每个品种只留一行，不保存每个 tick 或逐笔成交。

### K 线读取和积累

1. 当前页面品种订阅 business WebSocket 的 `15m / 1H / 4H / 1W`。图表本身可切换这四种周期及历史观察范围；不再订阅或接收入库 1 分钟 K 线。
2. 后端从 OKX REST 归档 K 线，旧版浏览器上传只做兼容校验。量化研究只从服务端来源的归档记录或 OKX REST 读取 K 线。
3. K 线使用数值品种与周期编号，主键为 `(instrument_id, interval_id, price_basis, open_time)`。MySQL 保存近期，持久 outbox 将已收盘 K 线归档到 ClickHouse；旧数据未知确认状态保持未知。未收盘推送不能覆盖已收盘数据，REST 最终数据可以修正量额。
4. 图表用最新价格更新当前蜡烛的临时预览；这些预览只在内存中，不能作为正式 K 线入库。
5. 初始／近期分页读取近期 K 线 API，并保存到分层数据库。超出近期约 1,440 根的范围后可读取远程历史接口；显式使用 `source=database` 时不访问上游。
6. 最近 API 与数据库可混合返回；结果带来源数量、游标和 `hasMore`。数据库未保存的历史不会自动生成。
7. K 线 WebSocket 断开时，每 15 秒依次读取各品种各周期最近两根，由后端自动保存。

关闭页面或切到后台会暂停页面的实时读取。保存队列只有页面内存，数据库故障时关闭页面可能丢失未确认推送。已收藏品种另有独立后台历史任务，回补 `15m / 1H / 4H / 1D` 已收盘数据并补齐服务停机期间新增行情，其游标保存在数据库中，不依赖页面保持打开。

### 成交量与成交额

| 字段 | 现货口径 | 永续口径 |
| --- | --- | --- |
| Ticker `volume24h` ← `vol24h` | 基础币数量 | 合约张数 |
| Ticker `volumeCcy24h` ← `volCcy24h` | 计价币成交额 | 基础币数量，不能当成 USDT 成交额 |
| Ticker `turnover24h` | `volCcy24h` 原始真实成交额 | 留空，由独立汇总接口提供 |
| Candle `volume` ← 数组第 5 项 | 基础币数量 | 合约张数 |
| Candle `quoteVolume` ← 第 7 项 `volCcyQuote` | 计价币真实成交额 | 计价币真实成交额 |
| Candle `confirmed` ← 第 8 项 | `true` 已收盘，`false` 未收盘 | 相同 |

永续“近24h成交额”取最近连续 96 根已收盘的 15 分钟 K 线的 `quoteVolume` 之和，不计当前未收盘 K 线。正常窗口从最近一个 15 分钟收盘边界往前 24 小时，和 Ticker 的精确滚动窗口有不到 15 分钟的时间差。接口返回 `windowStart / windowEnd / candleCount / complete / stale / warning`；窗口缺失时金额为 `null`，有上次完整结果则保留其窗口并标记缓存。

优先读取数据库中窗口内已确认收盘的 15 分钟行情；不足时从近期 K 线接口单次补查至多 97 根，过滤窗口外和未收盘记录后再入库。后端每品种、每个窗口最多缓存 60 秒，前端每 60 秒刷新，与报价刷新分开。

旧历史记录的新增 `quote_volume`、`confirmed` 为空；重新读到对应正式 K 线才补齐，不把未知成交额写成0，不把未知收盘状态改成已收盘。

### 永续资金费率

`CryptoFundingService` 读取公共 `/api/v5/public/funding-rate`，每品种缓存30秒，前端30秒刷新。显示当前预估 `fundingRate`、下次结算时间及由两个结算时间之差推算的周期，不固定假定8小时。费率是比例值，例如 `0.0001` 显示为 `0.0100%`。

每次成功读取写入 `crypto_funding_observation`。它保存的是“当时看到的预估费率”，并保存结算状态与结算费率字段；不是一张保证每个结算事件都齐全的最终结算流水。接口失败可回读最新数据库观察值，并明确标记缓存／过期。

费率为正表示多头付空头，负表示空头付多头；界面展示预估费率，不计算某个账户实际应付金额或交易手续费。

### 全量历史导入

`CryptoHistoryImportService` 仅手动启动，当前范围为 BTC/ETH 现货 × 22 个周期，不含 1 分钟和 5 分钟 K 线，100 根/页，单工作线程，游标持久化。本次修改不恢复已暂停的导入，也不清除旧周期的数据或断点。导入状态的累计条数是导入任务统计，不是全库去重后的总行数。

### 自选历史自动入库

`WatchlistHistorySyncService` 使用独立线程，按每个精确品种与 `15m / 1H / 4H / 1D` 四个周期逐页读取 OKX 免费历史接口。返回范围受品种上市时间和上游实际可获取数据限制。已确认收盘、时间对齐及游标有效的数据先通过共享写入门面保存到研究库；写入成功后才推进 `market_watchlist_history_job` 的回补或增量游标。

完成回补后持续追更；重启、网络中断或数据库暂不可用后从持久断点重试，增量任务可分页追赶停机期间新增已收盘 K 线。任务只针对仍至少被一位访客收藏的品种调度。最后一个账号移除该精确交易对时，保留自选删除墓碑和持久清理状态，撤销回补任务，后台清理 MySQL 和 ClickHouse 中的对应行情、快照及断点。清理流程与写入、归档互斥；后台清理成功后方可重新添加并从头回补。部署时不批量扫除旧记录。页面每 15 秒读取状态，`importedPages / importedCandles` 表示成功处理页数和写入或更新数量，允许同一根 K 线被更新，不等于全库唯一记录数。

该任务与旧 `crypto_history_import_progress` 完全分离，不恢复 BTC／ETH 已暂停的批量导入。自选的现货与永续、XAUT 与 XAU 使用独立行情键，历史不能混用。

### 市场资讯推送

`Jin10NewsService` 复用一条金十公开快讯 WebSocket。后端接收历史快照和后续增删修订，按快讯 ID 合并并保留最近 50 条。浏览器在首页和 `/news` 通过同源 `EventSource` 接收 `feed` 事件。事件包含连接状态、更新时间和按时间倒序排列的快讯。中断期间页面保留已收到的列表，恢复连接后使用最新快照更新。正文经服务端转换为纯文本并保留段落，原文通过来源链接打开。

两个快讯接口使用本站会话，可由已登录访客访问。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/api/jin10/news?limit=30` | 只读内存快照 |
| GET | `/api/jin10/news/stream?limit=30` | SSE 首屏快照、状态及后续快讯 |

SSE 响应禁用缓存。部署代理时保留流式转发，允许在单个连接内逐条发送事件。

### 实时量化策略

`QuantLiveWorker` 在各环境每轮结束后等待 5 秒，读取交易所账户、实时买卖一档和新增已收盘 K 线，并传给 Python 策略。后台独立于浏览器执行。布林通道把所选 15m 或 4H 已收盘 K 线交给原版信号回调。

`OkxTradingGateway` 通过 HMAC-SHA256 签名发起官方 HTTPS 请求。后端分别读取 `OKX_DEMO_*` 和 `OKX_REAL_*`，模拟盘固定使用 `x-simulated-trading: 1`。Python 与浏览器处理策略输入及交易回执。

启动要求支持逐仓永续的账户模式及 `net_mode`。同一环境中每个合约限定一个活跃策略。后台核对净仓、挂单和策略账本，再发送逐仓限价只挂单。平仓单固定 `reduceOnly=true`。每笔开仓前回读 OKX 的逐仓杠杆，超过 20 倍或无法确认时拦截该笔开仓。

客户端 UUID 委托归属在 HTTP 下单之前写入 `quant_live_order`。查询不确定时不换 ID 重发；委托接受后查询真实状态，按实际累计成交和均价计算官方回调的增量成交。策略外挂单或持续的持仓不一致会停止实例。

停止撤销本实例挂单和本地停止单，保留已成交持仓和历史账本。撤单未确认时保持 `STOPPING` 并重试。停止响应会尝试重新核对交易所仓位。详细流程见 [实时量化说明](QUANT_LIVE_TRADING.md)。

## 4. 数据库

K 线已采用 MySQL + ClickHouse 分层结构：

| 数据 | 位置 | 用途 |
| --- | --- | --- |
| 品种、周期、迁移标记、版本分配 | MySQL `market_*` 字典及管理表 | 数值编号、二进制周期、固定分片归属 |
| 近期 K 线 | MySQL `market_candle_hot` | 默认最近2天，按日分区，未收盘数据不按时效删除 |
| 归档队列 | MySQL `market_candle_outbox` | 与 K 线事务提交，失败持久重试 |
| 长期历史 | ClickHouse `market_candle_history` | 月分区，按品种／周期／口径／时间排序，版本去重 |
| 旧 K 线表 | MySQL `crypto_candle_history` | 保留迁移前数据；新模式不继续写入 |
| 最新报价 | MySQL `crypto_ticker_latest` | 每品种最新快照 |
| 预估费率观察 | MySQL `crypto_funding_observation` | 已观察的预估值与结算时间 |
| 外部历史导入进度 | MySQL `crypto_history_import_progress` | 断点保持，外部导入仍暂停 |
| 自选身份与收藏 | 专用 MySQL `market_research` 中的 `market_watchlist_owner / market_watchlist_item` | 登录账户收藏版本、精确品种及删除标记；旧浏览器列表迁移不复活删除项 |
| 自选历史断点 | 专用 MySQL `market_research.market_watchlist_history_job` | 四周期回补与增量游标、重试时间、实际写入或更新计数 |
| 自选历史冷热层 | 研究 MySQL `market_candle_hot / market_candle_outbox`；ClickHouse `coinscope_watchlist.market_candle_history` | 独立行情与归档范围；复用冷热读写、版本去重和回读核对 |
| 实时策略实例 | MySQL `quant_live_session` | 参数、生命周期、行情游标、运行变量、日志和实例唯一运行键 |
| 实时委托归属 | MySQL `quant_live_order` | 客户端 UUID、交易所订单 ID、实际状态和停止／重启撤单依据 |

新 K 线量额改为 DECIMAL(36,18)，价格精度不变。state=0/1/2 分别为未知／未收盘／已收盘；训练只用2。迁移旧 NULL 状态不会推定为已收盘。

新表由 `storage/mysql.sql`、`storage/clickhouse.sql` 和版本迁移组件管理；原有 JPA 表仍使用 Hibernate update。最终归档回读核对字段与版本后，才删除超龄热层行。两层重叠按版本合并，旧表保持完整。详细建表、容量与生产分片边界见 [数据库设计](DATABASE_DESIGN.md)。

当前是本机单节点方案，不代表已经实测数万个品种的生产吞吐。后台为自选品种持续采集四周期已收盘行情；完整逐笔／盘口采集、多分片和 ClickHouse 副本尚待实现。

本次本地迁移已核对400,972根旧记录；ClickHouse归档400,944根，28根未收盘记录留在热层，归档队列为0，旧表及PAUSED导入断点保留。冷热两层近期记录会重叠。具体构建、运行与数据记录见 [迁移记录](STORAGE_MIGRATION_2026-10-08.md)。

## 5. HTTP 接口

统一前缀 `/api/crypto`。GET 读取远程行情时也会保存结果。

| 方法 | 路径 | 返回 / 作用 |
| --- | --- | --- |
| GET | `/tickers?instIds=...` | 1–32 个品种报价，按 SPOT / SWAP 分组读取 |
| GET | `/{instId}/ticker` | 单品种报价 |
| GET | `/watchlist` | 当前登录账户的 `{instIds,revision,history}`；history 包含四周期任务状态 |
| POST | `/watchlist/migrate` | `{instIds:[...]}` 合并旧收藏，保留删除墓碑 |
| POST | `/watchlist/{instId}` | 验证实际行情后添加该精确品种；建立或继续历史任务 |
| DELETE | `/watchlist/{instId}` | 删除该精确收藏，最后一个账号移除时排队清理该品种行情与断点 |
| GET | `/{instId}/history?bar=15m` 或 `range=1M` | 升序 K 线数组；图表周期支持 `15m / 1H / 4H / 1W` |
| GET | `/{instId}/history/page?bar=15m&before=毫秒&limit=300&source=auto` | 分页数组、实际来源、游标、是否还有历史；`source=database` 不读上游 |
| GET | `/{instId}/turnover` | 连续 96 根已收盘 15 分钟 K 线的成交额与窗口／完整性元数据 |
| GET | `/{instId}/funding-rate` | 永续预估费率、结算时间、数据时间、缓存状态；现货返回400 |
| POST | `/stream/archive` | 旧客户端兼容入口。有效批次返回 204，空批次返回 400 |
| GET | `/history/import` | 手动导入任务状态 |
| POST | `/history/import` | 手动开始／继续导入，请谨慎与暂停状态区分 |
| GET | `/storage/status` | 分层存储模式、归档状态；`exactCounts=true` 为人工精确计数 |
| GET | `/actuator/health` | 健康状态，路径不带 `/api/crypto` 前缀 |

业务接口使用登录会话。推送保存接口校验数量、品种、周期、时间和价格，但不能证明浏览器转发的数据一定来自交易所。预测正式数据采集宜由后端直接接收上游，避免依赖浏览器作为可信输入。

量化 API 按环境使用 `/api/quant/live` 和 `/api/quant/real`。服务端根据登录会话和权限分配账本归属。公开合约规格通过 `GET /api/quant/live/instruments/{instId}` 读取，历史回测通过 `POST /api/quant/backtests` 执行。账户 `equity` 取 USDT 明细，`totalEquityUsd` 取交易所的美元口径 `totalEq`。完整路径见 [量化接口](QUANT_LIVE_TRADING.md#api)。

## 6. 自选技术面与保留的研究模块

`/api/crypto/{instId}/candle-outlook` 由 Java 有界读取 OKX 免费历史 K 线，返回最多 200 根在截止日期前已收盘的数据。价格采用最后一根历史收盘价；周期支持 `15m / 1H / 4H / 1D / 1W`，日线和周线按北京时间切分。按品种、周期、截止时点隔离缓存，前端取消旧选择请求；历史选择不轮询，最新选择每分钟更新。历史不足、缺口或应有的最新收盘缺失时明确提示。旧 `/technical-outlook` 兼容接口保留。计算口径见 [TECHNICAL_OUTLOOK.md](TECHNICAL_OUTLOOK.md)。

以下为保留的原 BTC 研究模块，固定 `BTC-USDT-SWAP + 1H`。`PredictionWorkbenchView.vue` 当前没有路由入口，`ml-service` 为可选 `research` profile；已有结果及模型卷保留。原流程、字段和成本口径见 [PREDICTION_WORKBENCH.md](PREDICTION_WORKBENCH.md)。

```mermaid
flowchart LR
    U[Vue 预测工作台] -->|版本 / 任务 / 结果| A[Java prediction API]
    O[OKX 正式已收盘小时 K线] -->|显式有界同步| A
    A <-->|复用 writer / reader| D[(MySQL 热层 + ClickHouse 历史)]
    A -->|连续闭合行情快照与规则| ML[FastAPI: HGB 训练 / 预测 / 回测]
    ML -->|评估 / 规则依据 / 权益与成交| A
    ML --- V[(模型持久卷)]
    A --- R[(MySQL 规则版本 / 模型元数据 / 任务 / 预测与报告)]
```

Java 负责输入边界、访客隔离、不可变规则版本、共享行情同步、排队任务和持久化。Python 不持有交易所凭据或数据库密码，只接收经验证的有界行情快照；模型文件由服务端 UUID 注册。训练和回测在独立容器中执行，不阻塞原行情请求。

特征只使用当前及之前的正式数据；未知未来标签排除，时间切分边界隔离整个预测窗口。训练评估后重新拟合的模型只供当前预测，历史回测自行训练过去模型并仅交易样本外区间。预测保存依据时间、生成时间、模型和规则版本，未来目标 K 线收盘后补充实际分类。

回测采用下一根开盘成交、双边费用与滑点、保守同根止损优先及无杠杆敞口。第一版未计入资金费率、保证金和盘口撮合，报告明确列出假设。公开 OI、费率、订单簿的当前观察值不会拼成虚构历史特征。

API 前缀 `/api/prediction`，提供 `/state`、`/strategies`、`/data/sync`、`/models/train`、`/backtests`、`/tasks/{id}` 和 `/predict`。同步／训练／回测返回异步任务；配置、模型和报告按 `X-Paper-Account` 访客 UUID 隔离。此项目仍未提供正式认证。

## 7. 维护与运行

- 普通启动：`docker compose up --build`。Docker Hub不可达时可复用缓存镜像和本机Maven缓存离线编译，再通过 `backend/Dockerfile.runtime` 包装JAR。
- 生产前端镜像使用构建后的静态资源。更新前端源码时重新构建部署的前端镜像。
- 停止服务可用 `docker compose down`，保留持久卷。不要用删除卷的命令停止带历史数据的环境。
- 修改量化凭据后使用 `docker compose up -d --no-deps --force-recreate backend` 重新注入环境。更新前先核对仓位、挂单与策略上下文。Java 重启后按运行快照及交易所状态核对恢复，已成交持仓保留。见 [停机与恢复规则](QUANT_LIVE_TRADING.md#停止重启与记录)。
- 保存队列和行情显示是不同状态；行情仍在更新不等于数据库已经成功保存，页面保存失败提示需单独看。
- 当前尚未保存完整订单簿、逐笔成交历史或每一个报价tick。需要这些特征时先设计新采集与存储，不从最新快照伪造历史。

## 官方字段依据

- [Ticker / Candle 成交量与成交额字段](https://app.okx.com/docs-v5/en/#order-book-trading-market-data-get-tickers)
- [公共资金费率、结算时间与费率含义](https://my.okx.com/docs-v5/en/#public-data-rest-api-get-funding-rate)
- [REST 认证与固定模拟盘请求头](https://www.okx.com/docs-v5/en/#overview-demo-trading-services)
- [合约委托、张数与 reduceOnly](https://www.okx.com/docs-v5/en/#order-book-trading-trade-post-place-order)

架构与模块划分基于本项目当前实现。预测概率校准、全天候数据采集和完整永续资金费用回测仍待扩展。
