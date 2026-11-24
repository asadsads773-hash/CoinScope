# CoinScope

一个现货与永续合约行情工作台，包含 Vue 3 前端、Spring Boot API、单品种按时点技术分析、官方 vn.py CTA 实时策略服务，以及 MySQL + ClickHouse 分层持久层。市场数据通过 OKX V5 公共行情接口获取。点击品种后可选择 K 线周期和日期，查看截至该时点的看涨／看跌／中性震荡判断，无需训练模型；量化策略通过 OKX 官方模拟盘 API 执行模拟委托。

当前部署、数据流、数据库和预测模块接入方案见 [架构说明](docs/ARCHITECTURE.md)；全部业务源文件职责见 [代码索引](docs/CODE_MAP.md)。数万个品种的表结构、容量和迁移见 [数据库设计](docs/DATABASE_DESIGN.md)。

服务器需要通过订阅代理访问公共行情 REST 与 WebSocket 时，按 [公共行情代理部署](docs/MARKET_PROXY.md) 配置独立代理容器。

## 快速启动

需要 Docker Desktop（含 Docker Compose）。在项目根目录执行：

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
# 首次启动前编辑 .env，设置 CLICKHOUSE_PASSWORD 和 AUTH_BOOTSTRAP_USERNAME / AUTH_BOOTSTRAP_PASSWORD。
docker compose up --build
```

打开 <http://localhost:5173>，使用管理员配置的账号密码登录。会话通过 HttpOnly Cookie 维持；首次配置、HTTPS 和独立研究后端共享会话见 [登录模块说明](docs/LOGIN.md)。Docker 前端使用构建后的压缩静态资源，由 `server.mjs` 转发 API 和公共 WebSocket，避免线上逐个编译开发模块。HTML 每次校验版本，带版本号的资源长期缓存；私有 API 不缓存、不自动重放。前端镜像包含构建产物和依赖，不再用源码或旧依赖卷覆盖；更新后需重建前端镜像。开发仍可使用 `npm run dev`。Spring Boot 连接 Compose 中的 MySQL 和 ClickHouse。ClickHouse 只映射本机 `127.0.0.1:8123`，数据保存到持久卷。数据库映射到宿主机 `3307`（容器内仍使用 `3306`），避免与本机已有 MySQL 冲突；可在 `.env` 中通过 `MYSQL_PORT` 修改。

停止服务：

```powershell
docker compose down
```

停止时保留数据库持久卷和导入断点。不要把 `.env` 提交到 Git；公开行情不需要 OKX API 密钥，官方模拟盘量化交易需要额外配置后端模拟盘凭据。

## 本地开发

- 前端：`cd frontend; npm install; npm run dev`
- 后端与依赖：`docker compose up --build mysql clickhouse quant backend`
- 前端默认访问 `http://localhost:8080` 的后端代理；Docker Compose 会自动改为容器网络地址。

## 自选技术面

打开 `http://localhost:5173/watchlist`，点击对应现货或永续品种进入详情。主图周期为 `15分钟 / 1小时 / 4小时 / 1周`，默认 15 分钟，已移除 1 分钟按钮；周K每根代表一周，按北京时间周一零点切分，和「历史范围 → 近1周」的小时线区分。单品种「行情研判」支持选择 K 线周期（含周线）和北京时间截止日期；点击图表中的已收盘 K 线也可选择研判时点。自选列表不再集中展示所有品种的技术面。现货与永续使用各自的实际品种代码，独立保存自选和计算结果。

自选列表持久化到独立研究服务的数据库，按登录账户保存，浏览器缓存按账号分区。主后端与研究后端共用认证数据库和 Cookie 会话；同一账号在 `localhost:5173` 与 `localhost:5174` 使用相同服务端自选。添加和删除按精确 `instId` 提交，不用旧标签页的整份列表覆盖其他修改。服务端保留删除标记，旧端口或标签页再次迁移不会恢复已删除的收藏。网络失败时保留当前账号的本地列表和待同步操作，恢复后重试。原匿名账户的数据库记录保留，不自动认领。

添加自选后，后台自动回补该品种全部可获取的 `15m / 1H / 4H / 1D` 历史 K 线并持续追更，关闭页面不停止任务。每个品种和周期有独立持久断点，写入成功后才推进游标；服务重启或暂时失败从原断点继续。自选页显示回补状态、已存时间范围和累计写入或更新数量；数量是任务处理计数，不是数据库去重后的唯一 K 线总数。删除最后一个关注该精确交易对的自选时，停止入库，后台清理 MySQL、ClickHouse 中该交易对的 K 线、最新行情、资金费率快照和断点。清理完成后重新添加会从头回补。其他账号仍关注时保留共享行情；不删除交易、账户或另一市场的数据。

自选历史使用专用 MySQL `market_research` 和 ClickHouse `coinscope_watchlist` 分层库。市场研究和量化策略的新选项随当前账号自选更新，只列出经行情源确认开放的 USDT 永续。现货自选可以提供已确认的永续候选（如 XAUT 对应 XAU），但不会自动新增合约收藏。没有可用品种时提示管理自选；无法核验时可重试。移出自选不会停止已经启动的实例。新合约使用自身实际 K 线计算 P0/P1；未覆盖的配对研究与高级指标明确显示适用范围。模拟策略仍需核实真实合约规格及后台交易条件。独立服务配置见 [公开市场指标说明](docs/QUANT_MARKET_METRICS.md)。原 BTC／ETH 现货批量导入的历史断点保留，自选任务不会恢复该暂停导入。

研判价格采用截至所选时点最后一根已收盘 K 线的收盘价，MA50、MA120、MACD、RSI14、布林带只使用此前真实 K 线。新增固定 **4 小时多空点位**：回踩多、反弹空、突破多、跌破空，列出入场区间、触发条件、止损和按风险距离推导的 1R / 2R 计划目标；切换技术指标周期不会改变点位的 4H 口径，选择历史日期会同步回看当时的 4H 条件。日线以北京时间每日零点切分；历史不足时明确提示，不生成虚构胜率。公开接口不需要私有密钥，不自动下单。口径见 [自选技术面说明](docs/TECHNICAL_OUTLOOK.md)。

原复杂模型工作台已从导航收起，`/paper-trading` 跳转到自选页。原研究源码、结果及模型卷保留，`ml-service` 使用可选 `research` Compose profile，普通启动不依赖它；旧研究接口见 [原预测模块说明](docs/PREDICTION_WORKBENCH.md)。按时点研判不会恢复已暂停的 BTC／ETH 现货批量导入。

原本地现货账本、委托、成交、持仓及 `/api/paper-trading/*` 兼容 API 保留，原页面不再作为导航入口。业务接口要求登录，账户 UUID 由服务端会话确定；客户端 `X-Paper-Account` 无法覆盖登录身份。

vn.py 原始参考模板、固定提交和 MIT 许可证见 [引入说明](integrations/vnpy/README.md)，适配范围见 [融合说明](docs/VNPY_INTEGRATION.md)。Python／Qt 原始文件保留用于参考，当前运行的是 Vue／Spring Boot 适配版。

## 量化策略

打开 `http://localhost:5173/quant-strategies`，可选择六个官方 CTA 模板：双均线、布林通道、ATR 与 RSI、Dual Thrust、委托测试、海龟信号；仅接受 1 分钟输入的肯特纳通道、多信号、多周期不再提供运行入口，上游源码保留。页面为 OKX 官方模拟盘实时执行入口，品种来自已确认可用的自选永续，展示实际模拟账户、持仓、委托、成交与策略日志。官方 `CtaTemplate`、`TargetPosTemplate` 和策略类运行在独立 `quant` 容器；上游原始包和 MIT 许可保存在 `integrations/vnpy-cta/`。

另有五个 CoinScope 自定义模板：ADX 市场状态路由、TSMOM 动量、Z-Score 均值回归、Supertrend、Squeeze，共用年化波动率目标与仓位单位上限。新建实时策略与回测仅接受模板支持的 `15m / 1H / 4H`。独立 `/market-research` 页面显示市场状态、候选信号和数据检查；P2 订单流、资金费率、BTC / ETH 统计配对仅作研究，不自动下单。算法、参数与验证见 [策略扩展说明](docs/STRATEGY_EXPANSION.md)。

在本地 `.env` 填入 `OKX_DEMO_API_KEY`、`OKX_DEMO_SECRET_KEY`、`OKX_DEMO_PASSPHRASE`，然后重新创建后端。认证和凭据仅在后端处理，交易所请求固定使用 `x-simulated-trading: 1`。未配置时显示未配置状态，账户金额保持未知。本地已完成用户官方模拟账户的认证、账户模式和 USDT 余额只读验证；真实模拟下单与撤单尚未执行。旧现货账本继续独立保留。

启动要求合约账户和 `net_mode`。策略实例不设固定数量上限，同一合约、同一模板均可同时启动多个实例；每个实例单独记录委托和策略持仓，交易所账户显示该合约的合并净仓。启动时核对已有持仓、挂单是否全部属于受管策略，未归属的外部仓位或挂单仍需处理。每策略单位以合约张数表示，数量和限价按真实 `lotSz`、`minSz`、`tickSz` 校验；账户模式及杠杆由用户在 OKX 设置。后台持续执行，关闭页面不会停止；手动停止或服务重启只撤销本实例挂单，保留已成交持仓。配置、API 与完整运行规则见 [实时量化交易说明](docs/QUANT_LIVE_TRADING.md)。原 `POST /api/quant/backtests` 历史回测 API 仍可用，规则见 [回测说明](docs/QUANT_STRATEGIES.md)。

量化页新增“策略稳健性验证”：用当前固定参数检查最近 3000 根实际永续 K 线的全区间、三个时间段及双倍交易成本，计入末仓退出成本，并按真实合约单位计算。无需连接账户，不提交委托；时间分段不等于独立样本外验证。研究依据、口径和限制见 [稳健性说明](docs/QUANT_ROBUSTNESS.md)，公开 BTC / ETH 4H 基线与功能检查见 [验证记录](docs/QUANT_OPTIMIZATION_VALIDATION.md)。

独立市场研究页显示所选永续合约的未平仓合约量（Open Interest / OI）：OKX 平台该合约张数、折合 BTC / ETH 数量、美元价值及官方数据返回时间。公共 OI 每 10 秒刷新，切换合约即时更新，读取失败可单独重试。

市场研究页与 BTC / ETH 行情详情接入 OKX 免费公共 OI、资金费率、主动买卖成交量、窗口 CVD、多空人数比、现货／永续基差、前 20 档订单簿不平衡、成交量和真实成交额、近到期平值期权 Call／Put IV、当前未到期期权 OI，以及公共 WebSocket 强平样本。量化页保留策略执行流程，并提供市场研究入口。现货详情的主动买卖量按现货币种统计，其余衍生品指标明确标注对应永续或期权范围。CVD 缺桶先从同一合约公开接口补查，仍有缺口时仅展示最新连续窗口，并标明缺桶及窗口重置。新增免费 BTC 独立口径 ELR 参考和 Coinalyze 覆盖币种的跨交易所 24 小时强平约数；来源、数据日期、储备与 OI 范围和不完整覆盖均明确展示。它们不等于口径匹配的全市场标准 ELR 或无遗漏强平总量。数据口径、接口与独立研究服务启动规则见 [公开市场指标说明](docs/QUANT_MARKET_METRICS.md)。

## 行情 API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/api/crypto/tickers?instIds=BTC-USDT,ETH-USDT` | 读取 1–32 个现货或永续合约报价 |
| `GET` | `/api/crypto/{instId}/ticker` | 读取单个品种报价 |
| `GET` | `/api/crypto/instrument-availability?instIds=QQQ-USDT,QQQ-USDT-SWAP` | 按上游市场目录核验 1–32 个精确交易对，返回 `available`、`missing`、`inactive` 或 `unavailable` |
| `GET` | `/api/crypto/watchlist` | 当前登录账户的精确品种列表、版本号和四周期自动入库状态 |
| `POST` | `/api/crypto/watchlist/migrate` | `{instIds:[...]}` 合并浏览器旧收藏，保留服务端删除标记 |
| `POST` | `/api/crypto/watchlist/{instId}` | 验证实际品种行情后添加收藏，并建立或继续历史入库任务 |
| `DELETE` | `/api/crypto/watchlist/{instId}` | 仅移除该精确收藏，不联删对应市场；最后一个账号移除时排队清理该品种行情与断点 |
| `GET` | `/api/crypto/{instId}/technical-outlook` | 自动日线技术面、MA50／MA120、RSI14、MACD、布林带和中文解释 |
| `GET` | `/api/crypto/{instId}/candle-outlook?bar=1D&asOf=带时区ISO时间` | 按所选时点与周期返回已收盘 K 线、历史收盘价和技术研判；省略 asOf 时分析最新已收盘数据 |
| `GET` | `/api/crypto/{instId}/history?range=1M` | 读取 K 线；历史观察范围为 `1D`、`1W`、`1M`、`3M`、`1Y`，月和年按北京时间日历计算并包含边界 K 线；图表粒度可用 `bar=15m`、`1H`、`4H`、`1W` |
| `GET` | `/api/crypto/{instId}/history/page?bar=15m&before=时间戳&limit=300` | 分页读取 K 线，返回来源、游标、是否还有历史；`before` 为毫秒时间戳，返回比它更早的数据 |
| `GET` | `/api/crypto/{instId}/turnover` | 连续 96 根已收盘的 15 分钟 K 线真实成交额、统计窗口与完整性；按窗口缓存最多 60 秒 |
| `GET` | `/api/crypto/{instId}/funding-rate` | 永续预估资金费率、结算时间与周期；读取结果入库，缓存 30 秒 |
| `GET` | `/api/crypto/{instId}/open-interest` | BTC / ETH 永续全市场 OI 张数、币数、USD 价值及返回时间，成功缓存 10 秒 |
| `GET` | `/api/crypto/{instId}/order-flow` | BTC / ETH 现货或永续主动买卖量及窗口 CVD；最近最多 100 个 5 分钟桶，单位为基础币，成功缓存 60 秒 |
| `GET` | `/api/crypto/{instId}/advanced-metrics` | 免费 BTC 杠杆独立参考、Coinalyze 覆盖市场 24 小时强平约数、来源日期／范围／可用状态 |
| `POST` | `/api/crypto/stream/archive` | 批量保存页面接收的原始实时报价、K 线；最多 32 个报价和 128 根 K 线 |
| `GET` | `/api/crypto/storage/status` | 分层存储与归档状态，人工核对可加 `exactCounts=true` |
| `GET` | `/actuator/health` | Spring Boot 健康状态 |

历史批量导入包含 `BTC-USDT`、`ETH-USDT`。SOL 和 XRP 已停用，任何以这两种资产作为基础币或报价币的交易对都会在本地校验时返回 `400`，不会读取或写入它们的历史 K 线。其余交易对继续使用相同的通用 `instId` 路由。

行情概览保留 BTC、QQQ、黄金，默认展示 `BTC-USDT`、`QQQ-USDT-SWAP`、`XAUT-USDT`。概览图表和详情按 OKX 市场目录核验现货／永续是否开放，不写死 QQQ 的市场范围；未上架、未开放与暂无法核验分别提示。搜索裸币种时优先使用 USDT 现货，只有确认现货未上架且永续已开放才转到永续；输入完整交易对不跳到另一个市场。黄金现货 XAUT 与永续 XAU 是不同交易代码，不共用 K 线。合约成交量以张展示，批量报价按 `SPOT` 和 `SWAP` 分组获取，WebSocket 订阅实际品种代码。

独立行情列表页已移除，访问 `/markets` 会跳转到行情概览；单品种详情继续使用 `/markets/:instId`，详情页返回入口指向总览。

自选页 `/watchlist` 提供“现货／永续合约”切换，两种市场的收藏按实际交易代码独立保存和管理。现货页只显示已收藏的现货，合约页只显示已收藏的永续；不会因切换自动生成另一市场的收藏。删除 `BTC-USDT-SWAP` 保留 `BTC-USDT`，反向删除亦然；黄金 XAUT 现货／XAU 永续同样分别管理。添加前按当前市场核验交易对，刷新、实时订阅与详情链接使用精确代码。已有收藏合并迁移到服务端，市场选择仍保存在当前浏览器；初始化过滤当前禁用品种时不回写删除旧存储。

### K 线与本地数据库

默认热层保留2天；归档核对成功后清理超龄行。旧表保持完整备份，新写入不再进入旧表。ClickHouse 的 FINAL 查询负责最新版本去重。自选四周期任务在独立研究库中执行全可用历史回补和增量追更。1 分钟 K 线不再用于查询、订阅、归档或新批量导入；本次调整不主动删除既有分钟数据、周期编号或断点。

- 最近 K 线由 `/api/v5/market/candles` 获取并去重写入 MySQL `market_candle_hot`，已收盘数据归档到 ClickHouse `market_candle_history`；接口失败时读取已保存的数据。
- 所有成功读取的 REST 报价自动写入 `crypto_ticker_latest`，每个 `inst_id` 保留最新快照；WebSocket 报价也按相同品种更新快照，较旧时间戳不会覆盖新报价。快照包含价格、24 小时高低／涨跌／成交量与行情时间，并非逐笔成交历史。
- 概览、详情与报价表展示成交额和永续预估资金费率；图表下方可切换成交量／成交额柱状图。现货成交额直接读取报价；永续成交额汇总截至最近 15 分钟收盘边界的连续 96 根已收盘 K 线的 `volCcyQuote`，不包含当前未收盘 K 线，也不把合约张数或基础币数量当作 USDT 金额。缺少完整窗口时显示空值，若有上次完整统计则标记缓存及原窗口。
- K 线新增 `quote_volume` 与 `confirmed`，原始 `volCcyQuote` 和收盘标记随 REST／WebSocket 保存。旧记录对应字段为空，重新读到正式数据后补齐。预估资金费率单独存为 `crypto_funding_observation`，记录观察时间和结算时间，供后续研究使用；它不等于完整最终结算历史。
- 页面开启期间，为当前显示的品种同时订阅官方 `/ws/v5/business` 的 `candle15m`、`candle1H`、`candle4H`、`candle1W`，将原始 OHLCV 保存至分层 K 线数据库，而不只保存当前打开的图表周期。实时积累的周线与自选后台回补的日线不是同一任务。
- 实时保存按批合并、单请求发送，失败自动重试；数据库确认成功后才移除待保存记录。K 线按品种、周期、开盘时间更新，同一根未收盘 K 线继续修正，成交量较小的过期推送不覆盖较新记录。图表根据最新报价生成的临时价格变化不会单独写为正式 K 线。
- K 线推送断开时，页面每 15 秒依次通过 REST 读取各品种／周期的最新两根，后端照常入库；推送恢复后停止该兜底。页面行情读取随生命周期工作：关闭页面或切到后台后暂停，重新打开后恢复。页面保存队列只存在内存中，数据库不可用时关闭页面会丢失未确认的推送；独立自选历史任务有数据库断点，继续补历史与停机期间新增已收盘数据，不恢复旧批量导入。
- 近期上游接口最多覆盖 1,440 根、单次最多 300 根。查看更早 K 线时，自动分页可调用单次最多 100 根的上游历史接口，也会合并本地 MySQL + ClickHouse 已存数据。
- 图表向左拖动到已加载数据的左侧会继续读取，也可以点击“更早 K 线”。追加后保持正在查看的时间窗口，并继续接收实时价格。
- 分页响应的 `source` 为 `api`、`database` 或 `mixed`；`apiCandles`、`databaseCandles` 为本页来源数量；`nextBefore` 为下一页游标；`hasMore` 表示是否还能继续读取。可传 `source=database` 强制只读本地数据。
- 查询和去重均按 `instrument_id + interval_id + price_basis + open_time` 区分；品种和周期有独立字典。现货历史不能用于永续图表；数据库未保存某品种／周期的更早数据时，页面明确提示，不生成假 K 线。
- 页面切换和历史分页不会启动已暂停的 BTC／ETH 现货批量导入；手动启动时仅覆盖当前允许的 22 个周期，不含 1 分钟和 5 分钟 K 线。

已有完整 JAR 时，可用 `docker build --pull=false --network=none -t real-time-quotes-backend -f backend/Dockerfile.runtime backend/target` 只打包运行镜像。JAR 必须先通过 Maven `clean package` 生成；离线 Maven 可读取本机已缓存的依赖，不需要重新下载。

首页、自选和详情页优先订阅 OKX 公共 WebSocket 行情，并将页面更新限制在每秒最多 5 次；连接断开时按 5 秒间隔请求 REST 兜底，上一请求尚未完成时会跳过后续请求，并自动重连。WebSocket 通过 Vite 同源转发，避免浏览器网络无法直连 OKX 时失去实时行情。浏览器标签页切到后台后会暂停行情连接，返回前台时重新连接并立即读取报价。OKX 的公开市场数据接口无需密钥。默认 REST API 域名为 `https://openapi.okx.com`；WebSocket 转发目标默认是 `wss://ws.okx.com`，可通过 `OKX_WS_PROXY_TARGET` 指定所在地区对应的官方主机。Compose 后端使用 Cloudflare DNS（`1.1.1.1`）与备用 DNS（`8.8.8.8`）解析外部 API；可通过 `CONTAINER_DNS_SERVER`、`CONTAINER_DNS_FALLBACK_SERVER` 分别修改，避免单个解析服务器超时使新容器失去公共行情。数据源和接口详情见 [OKX API V5 文档](https://www.okx.com/docs-v5/zh/)。

## 目录

```text
backend/       Spring Boot API、OKX 客户端、JPA 实体
frontend/      Vue 3、Vue Router、Pinia、ECharts
docs/          架构、代码索引、预测模块接入方案
quant/         官方 CTA 实时运行与历史回测适配
ml-service/    保留的可选机器学习研究服务（research profile）
compose.yaml   默认 MySQL、ClickHouse、API、quant、前端；可选 ML
.env.example   本地环境变量模板
```

## 后续扩展

已支持管理员配置账号密码登录与 Cookie 会话。新闻仍为页面占位；后续可添加偏好管理、持续行情采集和完整历史资金费率回测。
