# 公开市场研究与风险指标

独立 `/market-research` 页与 BTC / ETH 行情详情的主要指标使用 OKX 免费公共接口，与模拟交易账户和策略执行分别刷新。研究页可按品种／周期查看 P0 / P1 信号和 P2 数据检查；量化页提供研究入口。衍生品指标支持 `BTC-USDT-SWAP`、`ETH-USDT-SWAP`；现货详情显示对应币种永续与期权指标，并注明范围。主动买卖量支持 BTC / ETH 的 USDT 现货与永续。指标展示不会产生委托。

## 第一阶段

| 指标 | 数据源 | 统计口径与单位 |
| --- | --- | --- |
| 永续 OI | `/api/v5/public/open-interest` | 所选永续合约的 OKX 未平仓张数、BTC / ETH 数量、USD 价值 |
| 资金费率 | `/api/v5/public/funding-rate` | 所选永续下一结算时点的预估费率；原始比例乘 100 显示百分比，正值多头付空头，负值空头付多头，显示实际结算时间与周期 |
| 主动买卖成交量 | 永续 `/api/v5/rubik/stat/taker-volume-contract`；现货 `/api/v5/rubik/stat/taker-volume` | 永续按实际 `instId`、`unit=0`（基础币）读取；现货按 `ccy=BTC/ETH`、`instType=SPOT` 汇总该币种现货市场，不冒充单个 USDT 交易对；均为 5 分钟桶，官方数组顺序为时间、主动卖量、主动买量 |
| 累计成交量差 CVD | 对上述官方买卖量派生计算 | 按时间升序，`delta=buyVolume-sellVolume`，`cvd=Σdelta`；从返回窗口起点归零，最多 100 个桶，单位 BTC / ETH，不是资金净流入或完整历史累计 |
| 多空持仓人数比 | `/api/v5/rubik/stat/contracts/long-short-account-ratio` | `ccy=BTC/ETH`、`period=5m`；该币种合约多头账户数 / 空头账户数，不是个人仓位比或单个永续的持仓量比 |
| 现货与永续基差 | `/api/v5/market/ticker` | 同币种 USDT 永续最新成交价减现货最新成交价；百分比为价差 / 现货价 × 100，不年化 |
| 订单簿不平衡 OBI | `/api/v5/market/books?sz=20` | 买卖各前 20 档数量按张求和，`(bidSize-askSize)/(bidSize+askSize)`，范围 -1 到 +1，不是订单人数比 |
| 成交量 | `/api/v5/market/ticker` | 永续 `vol24h` 为张，`volCcy24h` 为 BTC / ETH 数量 |
| 成交额 | `/api/v5/market/candles` | 复用现有服务的连续 1,440 个分钟桶 `volCcyQuote`，USDT，包含仍在累积成交的当前分钟；窗口与精确滚动 24 小时可能相差不到一分钟 |
| 期权 IV | `/api/v5/public/opt-summary`、`/api/v5/public/instruments`、`/api/v5/market/index-tickers` | 同币种 `BTC-USD` / `ETH-USD` 期权，选最近未到期日，再选最接近指数价格的行权价；分别展示 Call / Put 的 `markVol`，原始小数 × 100 显示百分比，保留期权合约代码 |
| 期权 OI | `/api/v5/public/open-interest?instType=OPTION`、期权品种元数据 | 同一家族当前 `live` 且未到期合约的 `oi`、`oiCcy`、`oiUsd` 汇总；显示覆盖合约数；任一对应字段或合约缺失时，其汇总保持空值，不把部分覆盖当完整总量 |
| 强平推送样本 | 公共 `/ws/v5/public` 的 `liquidation-orders`，`instType=SWAP` | 只展示所选永续的本页接收样本，数量为张，`bkPx` 为强平标记价；不计算完整强平量或金额 |

现货和永续报价分别校验品种、类型及时间，允许的报价时间差不超过 30 秒。基础报价、订单簿、OI 和期权指标接受最近 120 秒内、未来不超过 5 秒的数据；Rubik 5 分钟人数比接受最近 20 分钟内的点。基差允许正负值；订单簿分母为零时没有有效 OBI。不存在的数值保持 `null`，页面显示“—”，真实零值保留为零。

成交额未补齐时保留成交量、显示空成交额和提示；已保存但过期的成交额带明确过期提示及窗口时间。成交额不使用“合约张数 × 最新价格”估算。期权 IV 是参考合约的标记隐含波动率，不是不同期限、行权价 IV 的平均；期权 OI 与个人模拟持仓无关。

主动买卖量卡片展示窗口合计，图表提示显示每个 5 分钟桶的买量、卖量、差额与累计 CVD。现货官方文档称时间为“数据产生时间”；本次实际数据与 5 分钟 K 线成交量对照后，现货按桶结束边界减 5 分钟归一化为起点，永续按返回时间作为起点。这一对齐来自实际样本核对，官方文档未明确保证两种接口始终采用同一时间语义。窗口终点为最后一个已完成桶的结束时刻，不包含尚未结束的桶；最近桶可能延迟或修订。窗口起点、终点与单位随响应返回；刷新后的滚动窗口可能移动，CVD 会重新从新起点计算，不能跨窗口直接当作同一个无限累积序列。缺失、冲突或不连续的桶必须明确报错或说明覆盖范围，不能插入零成交量补造数据。

## 刷新与接口

所有下列接口为 GET，需要本站登录 Cookie，不需要 `X-Paper-Account` 或交易所私有密钥。除 `order-flow` 同时接受 BTC / ETH USDT 现货外，其余研究接口接受 BTC / ETH 的 USDT 永续；已有资金费率接口还支持其他有效永续品种。无法可靠读取时返回 `502` 或明确的分项缺失提示，非法品种返回 `400`。

| 应用接口后缀 `/api/crypto/{instId}/...` | 页面刷新 | 后端成功缓存 |
| --- | --- | --- |
| `open-interest` | 10 秒 | 10 秒 |
| `funding-rate` | 30 秒 | 30 秒；失败时保留已保存费率并标明过期 |
| `order-flow` | 60 秒 | 60 秒 |
| `long-short-ratio` | 60 秒 | 60 秒 |
| `basis` | 10 秒 | 10 秒 |
| `order-book-imbalance` | 10 秒 | 10 秒 |
| `volume` | 60 秒 | 报价组合 10 秒；现有分钟成交额 60 秒 |
| `options-metrics` | 60 秒 | 30 秒；品种元数据 60 秒，到期时提前失效 |
| `advanced-metrics` | 60 秒 | 跨交易所强平 60 秒；BTC 杠杆参考 600 秒；失败分项处理 |

各项请求独立，单项失败不会阻止其他指标或策略操作。切换品种取消旧请求、清空旧数值，旧品种的迟到响应不能覆盖新选择。隐藏页面停止这些展示轮询，返回前台立即重读，后台策略运行不受影响。

强平频道经现有同源 `/okx-ws` 代理订阅，收到确认后才显示“已订阅”；连接超时、订阅失败、心跳超时会提示并重连。样本按事件时间排序、去重，仅保留本页最近 15 分钟最多 50 条，显示最近 8 条。切换合约清空样本；断线期间的数据不回补；关闭页面不保存样本。未收到推送不表示没有强平，不能把样本求和当作 OKX 或全市场强平总量。

## 缺桶修复与免费扩展来源

订单流永续窗口出现缺桶时，最多执行三次同品种、同单位、指定缺失时间范围的官方补查。仍有缺口时，仅返回最新连续尾段，重新从该尾段起点计算 CVD；较早的真实桶也被排除，不能跨缺口连接累计曲线。返回 `expectedBuckets`、`availableBuckets`、`missingBuckets`、`complete`，完整窗口缓存 60 秒，部分窗口 20 秒。重复时间的数据冲突仍报错；缺桶不填零。

`advanced-metrics` 使用免费公开页面，分项显示来源、范围和可用状态：

- Coinalyze 全部覆盖币种的 24H 强平统计，展示总额、多仓、空仓的来源取整约数。范围限来源支持的交易所与 COIN/USD、COIN/USDT、COIN/BUSD 合约，部分推送不完整，始终 `complete=false`、`approximated=true`；采集时间不冒充来源数据更新时间。读取失败可短暂保留最多五分钟内的真实旧值并明确标记 `STALE`，再失败则数值为空。
- AskTheTape 的 BTC 独立杠杆参考：固定核心场所 BTC 永续 OI / 来源地址映射所估计的交易所储备。页面显示原始 BTC 分子、分母、核心场所与储备映射的覆盖范围、已收盘数据日及来源构建时间。分子和分母覆盖不同、储备由链上锚点与净流量重建，响应为 `REFERENCE`，`canonicalStatus=UNAVAILABLE`，不代表标准同范围 ELR，也不是交易账户平均杠杆倍数。ETH 页面同样只显示这一 BTC 背景参考。数据日超过三天、构建超过两天、日期在未来或比值无法核对时拒绝展示。

来源读取使用固定 HTTPS URL、有界响应及超时，不使用私有密钥、不绕过登录或站点拦截。某一来源失败不阻断另一来源或 OKX 指标。口径匹配的 ETH / 全市场标准 ELR 和无遗漏全球强平总量仍需更完整的数据，公开样本不能替代。

独立研究部署通过内部 `PUBLIC_MARKET_SOURCE_URL` 调用计算服务的固定来源采集器；采集器只接受两个预设来源名，拒绝跳转，限制 1 MiB、两个并发及 12 秒整体超时，使用正常 HTTPS 校验。OKX 公共 API 仍由 Java 直接读取。研究后端沿用可配置备用 DNS，并通过 Docker 服务名访问 ClickHouse，避免宿主机别名无法解析阻止启动。

## 保留交易服务的独立研究部署

当正式 backend 运行旧版策略、需要保留其运行时，可在 `.env` 增加独立随机 `MARKET_RESEARCH_DB_PASSWORD`，并设置 `RESEARCH_API_PROXY_TARGET=http://host.docker.internal:8180`。先完成候选 backend / quant 镜像构建，启动现有 ClickHouse，并建立研究归档库，然后执行：

```powershell
docker compose start clickhouse
# 首次部署必须创建研究专用库；下列默认库名与 compose.market-research.yaml 一致。
# 若设置 WATCHLIST_CLICKHOUSE_DB，需将下列库名改为同一个已核对的标识符。
docker compose exec -T clickhouse sh -c 'clickhouse-client --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD" --query "CREATE DATABASE IF NOT EXISTS coinscope_watchlist"'
docker compose -f compose.yaml -f compose.market-research.yaml up -d --no-build market-research-backend
docker compose -f compose.yaml -f compose.market-research.yaml up -d --no-deps --no-build frontend
# 可选 5174 预览：
docker compose -f compose.yaml -f compose.market-research.yaml --profile research-preview up -d --no-deps --no-build market-research-preview
```

该服务使用专用 MySQL 数据库、独立计算服务和无交易凭据 backend，默认重启策略为 `unless-stopped`。研究历史热数据与任务断点存放在专用 MySQL，冷归档使用 `coinscope_watchlist`；它与原归档库的品种编号空间独立，不能混用。Vite 将研究、只读合约规格、自选同步、历史读取与研判、订单流和高级指标请求转发到它；交易账户、实例、委托继续使用原 backend。普通整套新版部署可以保持 `RESEARCH_API_PROXY_TARGET=http://backend:8080`，无需另开服务。

自选同步使用 HttpOnly、SameSite=Lax 的登录 Cookie，在同一主机的 5173 / 5174 端口共享；两个后端须按 [登录模块](LOGIN.md) 连接同一认证库。请通过同一主机名访问；`localhost` 与 `127.0.0.1` 属于不同 Cookie 域。每个精确 `instId` 独立添加或移除，现货移除不会移除永续。浏览器缓存和待同步操作按登录账户分区，已删除记录不会被迟到迁移复活。没有网络时保留当前账号本地清单和待同步操作，恢复后按单品种重试。

`WATCHLIST_HISTORY_ENABLED=true` 时，每个自选品种自动创建 `1m / 15m / 1H / 4H / 1D` 五个任务，分页回补 OKX 实际可返回的全部历史，只写已确认收盘 K 线。任务断点、写入或更新计数及重试时间持久保存，写入成功后才推进游标；中断后补齐新增区间，随后按收盘边界追更。删除最后一个关注该精确品种的自选时，停止任务并后台删除对应 K 线（热层、归档队列和冷库）、最新行情、资金费率快照及导入断点；清理完成后重新添加会从头回补。其他账号仍关注时保留共享行情；公开行情仍可向 OKX 查询，但已移除品种不会重新入库，直至明确重新添加。页面的写入计数包含更新，数据库唯一 K 线数应按存储表另行核对。该任务不恢复原已暂停的 48 周期批量导入。

## 官方依据

- [OKX 合约多空人数比](https://www.okx.com/docs-v5/en/#trading-statistics-rest-api-get-contract-long-short-ratio)
- [OKX 合约主动买卖成交量](https://www.okx.com/docs-v5/en/#trading-statistics-rest-api-get-contract-taker-volume)
- [OKX 现货主动买卖成交量](https://www.okx.com/docs-v5/en/#trading-statistics-rest-api-get-taker-volume)
- [OKX 资金费率](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-funding-rate)
- [OKX 行情与订单簿](https://www.okx.com/docs-v5/en/#order-book-trading-market-data)
- [OKX 持仓总量](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-open-interest)
- [OKX 期权定价](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-option-market-data)
- [OKX 强平推送与范围限制](https://www.okx.com/docs-v5/en/#public-data-websocket-liquidation-orders-channel)
- [Coinalyze 免费公开全币种强平统计及覆盖说明](https://coinalyze.net/category-all/liquidations/)
- [AskTheTape 独立 BTC 杠杆比值与原始测量口径](https://askthetape.com/m/estimated-leverage-ratio/)

## 验证

单位、基差和 OBI 计算、时间校验、缺失覆盖、到期选择、缓存、品种切换、迟到响应及 WebSocket 生命周期分别由后端与前端测试验证。实际 HTTP 和浏览器读取证据保存在 `output/quant-analytics-*`、`output/playwright/quant-analytics-*`；公共强平频道的真实订阅和推送证据在 `output/playwright/quant-liq-probe.log`。验证过程只读取公开指标和账户状态，不启动策略或提交交易所订单。

2026-10-11 验证：后端 280 项、前端 72 项测试及构建通过；部署后的 BTC / ETH 六个公共接口返回真实数据，两个成交额窗口均完整；浏览器快速切换、10 秒基础指标轮询、强平订阅确认和桌面 / 375px 布局通过，未发现页面错误。原现货模拟账本重启后核对一致，历史导入保持 `PAUSED`、3,699 页 / 369,900 根。

2026-10-12 验证：后端 378 项、前端 105 项测试及构建通过；已更新本地运行服务。BTC / ETH 现货与永续四个主动成交接口均返回 100 个连续 5 分钟桶，验证币种单位、买卖数组顺序、桶内差额、窗口合计、CVD 累积与结束时间；资金费率及原有六项接口读取正常。详情页和量化页实际数据、BTC / ETH 快速切换、强平订阅、375px 布局及九个原策略入口通过，浏览器无页面异常；未启动策略或提交交易所订单。历史导入仍为 `PAUSED`、3,699 页 / 369,900 根。验收时发现首选容器 DNS 超时，已添加可配置的备用 DNS 并复核正常访问。

本次接口证据在 `output/market-indicators-api-proof.json`；浏览器验收脚本、结果与桌面 / 手机截图在 `output/playwright/market-indicators-*`。完整后端测试与打包日志在 `output/market-indicators-backend-tests-build.log`，前端测试日志在 `output/market-indicators-frontend-tests.log`。

2026-10-14 验证：后端 503 项、前端 154 项、Python 73 项测试以及前后端构建通过。实际双端口、多标签页、自选删除防复活、现货与永续独立、QQQ 真实合约规格与五个 P0/P1 信号、六周期后台写入和 375px 布局通过。MySQL 热层与 ClickHouse 归档均有实际记录，QQQ 日线回补完成，其余周期按断点继续；处理计数包含写入与更新。主 5173 的 ETH 研究和 CVD 连续窗口，以及免费 BTC 杠杆参考和有范围限制的 24H 强平汇总均通过真实接口和浏览器读取。测试账户收藏已清理，行情与任务断点保留；未提交交易所订单。旧导入仍为 `PAUSED`、3,699 页 / 369,900 根。

证据：`output/playwright/watchlist-history-final-proof.json`、`main-research-fix-final-proof.json`，对应截图和脚本在同一目录；历史真实任务、只读 API 记录在 `output/watchlist-history-live-api-final.json`、`output/watchlist-history-read-api-proof.json`。完整后台历史可能需要长时间回补，本次验证不宣称所有周期全部历史已经完成。
