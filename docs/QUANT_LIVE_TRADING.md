# OKX 官方模拟盘实时量化交易

## 临时断线与自动重试（2026-11-02）

所有模板共用同一恢复规则：在执行策略 step 或提交委托之前，账户、合约行情或历史行情发生网络读取失败、HTTP 429/5xx、读取限频或报价过期时，实例保持 RUNNING，消息显示“暂停新交易”。按实例等待 15、30、60 秒后重读并重新核对账户及仓位，成功后恢复正常执行，不反复撤销已有挂单或清空运行变量。前端显示 RUNNING 时，应同时查看该实例消息及行情时间；断网期间不能保证本地条件单及时触发。

策略执行或委托提交已经开始之后的失败，不会通过重放 step 自动重试，以避免重复下单。认证失败、仓位冲突、行情数据缺口、无效数据及程序异常继续执行原安全停止和核对规则。手动停止仍有效；服务重启仍执行原有撤单核对，不盲目恢复内存策略。之前已经进入 ERROR 的实例需要核对账户后在页面手动重新启动，此补丁不自动重启旧实例或发送测试订单。

更新：2026-10-31。页面入口为 `/quant-strategies`。当前主流程是启动官方 vn.py CTA 策略，由后台监听行情并通过 OKX 官方模拟交易 API 下单、查单和撤单；页面显示交易所返回的账户、持仓、委托、成交及策略日志。

`/paper-trading` 仍是项目自己的现货模拟账本，两个账户系统互相独立。历史回测 API 保留，规则见 [QUANT_STRATEGIES.md](QUANT_STRATEGIES.md)，量化页面的主流程已切换到实时模拟盘。

页面的“策略稳健性验证”是独立只读入口，无需账户连接，可对当前参数检查真实永续历史的时间分段和双倍成本。它不启动或停止实时策略，也不构成启动许可或盈利认证。详见 [稳健性验证](QUANT_ROBUSTNESS.md)。

## 配置与启动

在 OKX 模拟交易页面创建具有读取和交易权限的模拟盘 API Key，将以下变量填入项目根目录的本地 `.env`：

```dotenv
OKX_API_BASE_URL=https://openapi.okx.com
OKX_DEMO_API_KEY=
OKX_DEMO_SECRET_KEY=
OKX_DEMO_PASSPHRASE=
OKX_DEMO_HTTP_PROXY=
```

这三项凭据只注入后端容器，不提交到源码、不发送到浏览器或 Python 策略服务。修改 `.env` 后重新创建后端，让 Compose 重新注入变量：

```powershell
docker compose up -d --no-deps --force-recreate backend
```

首次构建包含实时服务的版本：

```powershell
docker compose up -d --build backend quant frontend
```

打开 [量化策略页面](http://localhost:5173/quant-strategies)，确认连接状态、账户模式和真实合约规格，再选择模板、品种、周期及每策略单位张数，点击启动。启动要求 OKX 模拟账户支持永续合约，且持仓模式为 `net_mode`。项目不自动修改持仓模式、账户模式或杠杆。账户模式需要调整时在 OKX 模拟交易网页操作。

所有交易所请求固定添加 `x-simulated-trading: 1`，没有生产交易开关。API 域名限制为官方 HTTPS 主机 `openapi.okx.com`、`www.okx.com`、`eea.okx.com`、`us.okx.com` 或 `tr.okx.com`；认证请求不跟随重定向。选择与账号注册区域相符的官方域名。

私有模拟盘请求默认直连，不继承公共行情 `OKX_HTTP_PROXY` 或 JVM 系统代理。服务器无法直连时，可显式设置独立的 `OKX_DEMO_HTTP_PROXY=http://host:port`；它只用于已认证模拟盘请求，公共行情继续使用自己的代理配置。该变量只接受不含账号密码、路径、查询或片段的 HTTP 代理地址；留空保持直连，配置错误时拒绝启动，不会自动切换到公共代理或另一个官方区域域名。

HTTPS 通过 HTTP CONNECT 隧道传输，仍校验 OKX 的 TLS 证书，认证头与签名不作为代理认证或明文 CONNECT 头发送。只应明确配置受信任的代理；不要关闭证书校验或将签名、密钥写入代理地址、日志或浏览器。使用本项目的独立代理容器时，可明确设置为 `http://market-proxy:7890`，然后重新创建后端让环境变量生效。更改前先检查策略和委托状态，接入验证先读取账户配置、余额和持仓，不以下单测试连通性。

官方模拟盘仍使用全球 REST `https://openapi.okx.com` 与模拟请求头；区域账户须使用对应官方区域域名。参考 [OKX 模拟盘与认证说明](https://www.okx.com/docs-v5/en/)。

凭据未配置时，页面显示未配置，启动返回 `503`。公共合约规格可以独立读取，但账户金融字段为 `null`，不会建立 100,000 USDT 等替代资金账户。凭据无效、权限不足或网络不可用时，页面显示后端提供的错误状态。

## 策略与合约单位

实时交易品种为 `BTC-USDT-SWAP`、`ETH-USDT-SWAP`，接入全部九个固定版本的官方模板：

| 模板 | 官方类 | 输入 K 线周期 |
| --- | --- | --- |
| 双均线 | `DoubleMaStrategy` | 1m / 15m / 1H / 4H |
| 布林通道 | `BollChannelStrategy` | 1m / 15m |
| ATR / RSI | `AtrRsiStrategy` | 1m / 15m / 1H / 4H |
| Dual Thrust | `DualThrustStrategy` | 1m / 15m / 1H / 4H |
| 肯特纳通道 | `KingKeltnerStrategy` | 1m |
| 多信号组合 | `MultiSignalStrategy` | 1m |
| 多周期 | `MultiTimeframeStrategy` | 1m |
| 委托测试 | `TestStrategy` | 1m / 15m / 1H / 4H |
| 海龟信号 | `TurtleSignalStrategy` | 1m / 15m / 1H / 4H |

核心固定提交为 `c6e231caf32b7fc97e6459817fff66458cf7e7c4`（vn.py 4.5.0），CTA 固定提交为 `7a8768de9784dda35a7b261a7ade1dbfbff50919`（1.5.0）。原始类、指标和信号保存在 `integrations/vnpy-cta/runtime/`，未修改上游代码。实时适配器使用 `EngineType.LIVE` 和官方回调，不使用回测撮合器替代交易所成交。

2026-10-12 新增五个项目自定义模板：ADX 状态路由、TSMOM、Z-Score、Supertrend、Squeeze；这五个模板独立于上表的原始示例，共用波动率目标与持仓上限。P2 订单流、资金费率和统计配对通过只读研究接口展示，不提供自动启动入口。完整规则与当前预览状态见 [策略扩展说明](STRATEGY_EXPANSION.md)。

`unitVolume` 表示一个策略持仓单位对应多少合约张。实际下单数量为 `策略委托单位 × unitVolume`，不是 BTC/ETH 币数，也不乘 `ctVal`；`ctVal` 和 `ctValCcy` 是交易所返回的合约面值与面值币种，用于解释名义敞口。

每次启动从官方合约规格读取 `lotSz`、`minSz`、`tickSz`，数量必须达到最小值并符合步长，限价按实际价格步长取整。单笔最多 100 张。模板存在 `fixed_size` 时，还校验 `fixed_size × unitVolume`。多信号组合的目标持仓可达三个策略单位；海龟模板可逐步累积四个 `fixed_size` 单位，页面参数只表示每个单位，不能理解为总仓位上限。

开多、开空使用 `tdMode=cross`、`posSide=net`；平多和平空额外使用 `reduceOnly=true`，由交易所保证仅减仓。保证金、杠杆、手续费、资金费及成交价格均采用 OKX 模拟账户实际规则与回执，没有本地固定费率或滑点输入。

Dual Thrust 保留原版 UTC 日切和 14:55 UTC 退场规则。委托测试按新增实时报价计数执行四个委托动作；它需要的测试涨跌停价格由最新价上下 10% 派生，不表示真实交易所价格限制。普通策略使用真实买一、卖一，委托测试的委托仍发送至官方模拟盘。

## 行情与执行流程

```mermaid
flowchart LR
    UI[Vue 量化策略页] -->|启动 / 停止 / 查看| API[Spring Boot 实时策略服务]
    API --> DB[(MySQL 策略实例与委托归属)]
    API -->|历史预热 / 新收盘 K 线 / 账户快照| PY[Python 原版 CTA 策略]
    PY -->|PLACE / CANCEL 意图| API
    API --> GW[OKXDemoGateway]
    GW -->|固定模拟盘认证| OKX[OKX 官方模拟交易]
    OKX -->|真实账户 / 委托状态 / 累计成交| GW
    GW --> API
    API -->|实际回执与成交增量| PY
    API -->|策略状态 / 账户数据| UI
```

策略实例不设固定数量上限，同一合约、同一模板可以同时运行多个实例。Python 移除原 50 个上下文限制及同合约互斥，状态接口移除原最近 30 个实例截断，页面按唯一实例 ID 完整展示并可单独选择和停止。新实例的数据库活动键使用其 sessionId，不再使用合约品种，保留既有记录兼容。

启动会核对该合约的交易所净仓与全部受管策略持久成交之和，并检查未成交挂单归属。已经由其它受管实例持有的仓位和挂单允许并存；未归属的外部仓位或挂单仍需处理。随后读取该永续品种自己的最新已收盘历史，完成指标预热。预热时 `trading=False`，历史信号不补发委托。启动后的新 K 线按开盘时间去重，必须已收盘、连续且 OHLC 有效；历史缺口或过期报价会停止该实例并清理其挂单。

Java 后台每轮完成后等待 5 秒再轮询，执行与浏览器生命周期独立。关闭量化页面、切换标签页或退出浏览器都不会停止已启动策略。停止需要点击对应实例的停止按钮，或由明确的错误条件触发；后台仍需保持运行和网络连接。

报价只接受最近 30 秒内且不超过未来 5 秒的数据。本地停止单使用创建之后的新鲜最新价触发，触发后请求 OKX 模拟市价委托；停止单本身在 Python 内存中，不是预先驻留在交易所的保护单。常规策略委托为官方模板产生的限价单，不保证立即成交。

每次下单先把本实例 `clientOrderId` UUID 归属保存到 MySQL，再执行 HTTP。OKX `clOrdId` 使用同一个 UUID 去掉横杠后的 32 字符；重试先按此 ID 查单，只有交易所明确返回不存在才尝试提交，查询不确定时不生成另一个 ID 重发。下单和撤单回执表示请求接受后，还要查询委托真实状态。

下单结果未知时，记录未知调用结束时间。首次查不到订单不立即结束清理；至少等待 10 秒并再次收到交易所明确的订单不存在回执，才结束缺失订单的撤单确认。期间本实例保持 `STOPPING`，如果订单随后出现则只撤销该实例的实际订单。未提交过的本地命令单独确认取消，不伪造成交。

成交由累计成交张数和真实平均成交价核对，重复或较旧快照不会重复增加持仓。部分成交会更新策略持仓与官方 `on_order` / `on_trade` 回调；页面成交记录保留交易所实际成交 ID 与手续费。持久订单按实例和客户端订单 ID 归属，策略虚拟持仓按自身累计成交计算；同合约合并净仓包含全部受管实例及停止后保留的策略仓位。Python 每次只接收该实例的订单和持仓投影，同时保留真实账户与受管合并净仓的差额，原有连续三次持仓偏差停机检查继续生效。兄弟策略的正常挂单不视为手动挂单；真正新增的外部挂单或策略外仓位变化仍会触发核对和停止。

虚拟平仓数量不得超过本实例持仓扣除尚未完成平仓委托预留后的余额。单向账户中，同合约多个实例可能分别持有相反的策略仓位，交易所只显示合并净仓；此时策略虚拟平仓可能增加另一个方向的实际净敞口。因此共享品种时不强制把虚拟 `CLOSE` 当作交易所只减仓单；独占且实际减少净仓、不跨零的平仓才使用 `reduceOnly=true`。实际下单参数与虚拟开平意图一起持久化，重试沿用原参数。交易所 `reduceOnly` 的净仓语义见 [官方委托说明](https://app.okx.com/docs-v5/en/#order-book-trading-trade-post-place-order)。

## 停止、重启与记录

手动停止只撤销本策略有持久归属记录的挂单，以及尚未触发的本地停止单；不自动平仓，已成交持仓保留在 OKX 模拟账户中。撤单尚未确认时状态保持 `STOPPING`，后台继续核对和重试，不提前显示已停止。

后端重启后，数据库中未结束的实例转为停止清理状态，按 `quant_live_order` 记录撤销自己的交易所挂单。Python 重启导致旧运行上下文失效，也会进入停止清理。旧实例不会自动恢复信号执行；清理完成后用户可以新建实例。已成交持仓不会因服务重启自动平掉，仍记入原实例的持久成交账本及合约合并净仓，不转移给新实例。

`quant_live_session` 保存策略参数、状态、更新时间、行情游标、运行变量及日志快照；`quant_live_order` 保存客户端 UUID、交易所订单 ID、订单状态、最终下单意图 `intent_json` 及实例归属，初始化时兼容添加新可空列。本站通过账号密码和 Cookie 会话认证，策略实例的账户 UUID 由服务端登录身份确定，客户端 `X-Paper-Account` 无法覆盖。实际交易账户仍是后端配置的同一个 OKX 模拟账户；本站用户隔离不等于交易所资金账户隔离。

Python 每个实例仅保留最近 1,000 个终态订单和停止单，同时保留所有活动单、待确认命令及触发中的子单。页面优先展示等待触发单，完整交易所委托归属历史保存在 MySQL，持续运行不会无限累积 Python 历史对象。

账户金额使用实际币种字段：`equity` 为 USDT 资产明细的 `eq`，`totalEquityUsd` 单独表示交易所的美元口径 `totalEq`。交易所未提供的初始余额、累计手续费等字段保持空值。账户快照显示最近 100 笔成交和最近委托；执行与停止清理按持久委托 ID 单独查单，不依赖页面快照完整包含所有历史订单。

## 未平仓合约量（OI）

量化页面按当前选择的 BTC / ETH 永续合约显示 OKX 全市场未平仓合约量，与个人模拟账户持仓分别展示。数据来自公共 `/api/v5/public/open-interest?instType=SWAP&instId=...`，不需要 API 凭据，不受模拟账户连接状态限制，也不生成策略信号或交易委托。

| 页面 / API 字段 | 官方字段 | 单位与含义 |
| --- | --- | --- |
| `contracts` | `oi` | 未平仓合约张数 |
| `coinVolume` | `oiCcy` | 对应基础币数量，BTC 或 ETH |
| `usdValue` | `oiUsd` | 美元价值，单位 USD |
| `updatedAt` | `ts` | 官方数据返回时间，由毫秒时间戳转为 UTC ISO 时间 |

`coinSymbol` 为该合约的 BTC / ETH，`source` 固定为 `OKX`。三个数值直接取官方字段，缺失或空字段保持 `null`、页面显示“—”；交易所返回真实零值时显示零。不用张数冒充币数，也不把 USD 标为 USDT，不用个人账户持仓或价格换算估计 OI。

页面前台独立每 10 秒读取一次，隐藏或关闭页面时暂停这项展示轮询；后台实时策略仍继续运行。切换品种立即清空旧品种数据并取消旧请求，旧响应不能覆盖新选择；较旧时间不能回退较新快照。读取失败显示空值及独立重试，不阻止策略实例的启动、停止或状态读取。

后端按品种缓存成功响应 10 秒，校验响应的 `instType` 和 `instId` 精确匹配，仅接受最近 120 秒内且不超过未来 5 秒的官方时间。过期、时间倒退或非法数值返回 `502`，不回退为过期缓存。页面显示北京时间下的实际返回时间；10 秒表示本应用轮询间隔，不代表交易所保证每 10 秒发生 OI 变化。这项数据不写入历史导入任务。

## API

公开市场指标另见 [量化公开市场指标](QUANT_MARKET_METRICS.md)，包括多空人数比、基差、OBI、成交量与成交额、期权 IV / OI 和强平推送样本。这些展示与模拟交易执行独立，不会修改策略信号。

实时接口要求登录 Cookie，写请求另外携带 `X-CSRF-TOKEN`；账户 UUID 由服务端会话注入：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/quant/templates` | 九个模板、官方参数默认值和周期约束 |
| GET | `/api/quant/live/state` | 策略实例、OKX 模拟账户快照、连接状态和合约规格 |
| GET | `/api/crypto/{instId}/open-interest` | BTC / ETH 永续公共 OI，独立于私人模拟账户 |
| POST | `/api/quant/live/sessions` | 启动并完成历史预热 |
| POST | `/api/quant/live/sessions/{sessionId}/stop` | 停止实例并撤销自身挂单，保留持仓 |
| POST | `/api/quant/backtests` | 保留的历史回测 API；不执行交易所委托 |

启动请求字段为 `templateId`、`instId`、`bar`、`parameters`、`unitVolume`、`priceTick`。`priceTick` 必须来自当前合约真实 `tickSz`；历史预热数量由模板约束决定，实时界面不接受用户输入虚拟资金、手续费或历史测试区间。

OI 接口需要本站登录 Cookie，不需要 `X-Paper-Account` 或交易所私有认证头，返回 `{instId, contracts, coinVolume, coinSymbol, usdValue, updatedAt, source}`；`instId` 只接受 `BTC-USDT-SWAP`、`ETH-USDT-SWAP`。

内部 Python `/live/start`、`/live/step`、`/live/ack`、`/live/stop` 由 Java 调用。Python 仅生成交易意图并处理实际回执，不持有密钥，不自行模拟成交。

## 验证范围

网关已用本地 HTTP 模拟服务器验证精确签名、固定模拟盘请求头、查询幂等、模式和精度校验、部分成交状态、账户金额币种及撤单竞态。实时链路另有后端与 Python 测试，页面可以验证未配置、错误及运行状态。

当前本地凭据已配置完整，官方模拟盘账户配置和 USDT 余额读取均成功，实际账户为支持合约的 `acctLv=2`、`posMode=net_mode`。部署后的 Java 服务和浏览器页面已显示真实账户余额及两种合约规格；桌面及 375px 页面通过检查。实际账户上的双均线 4H 策略已完成历史预热、进入 `RUNNING`、停止到 `STOPPED`，检查前后交易所订单、成交和持仓未变化。

包含 OI 和新增公开市场指标的后端 280 项、前端 72 项测试通过；未改动的 Python 实时及回测测试此前 35 项通过。新增多空人数比、基差、OBI、量额、期权 IV / OI 已完成部署后的 BTC / ETH 真实公共数据读取、10 秒基础指标刷新、快速切换及 375px 布局验证，证据见 `output/quant-analytics-api-proof.json` 与 `output/playwright/quant-analytics-real-*`。强平公共频道已完成实际订阅并收到其他永续品种的真实样本；页面对当前 BTC / ETH 品种单独过滤，尚未收到样本时明确提示，不显示伪造数量。原 OI 验证证据保留在 `output/quant-oi-api-proof.json` 与 `output/playwright/quant-oi-real-*`。

部署后的内部 HTTP 链路另用明确标记的回执夹具验证九个模板启动/停止及成交增量反馈。没有提交该私人账户的交易所模拟订单，因此实际交易所下单、成交与撤单尚未完成联调；这些写操作目前验证的是 HTTP 模拟服务器和回执处理。认证成功和预热成功不能当作实际委托已成交。

本次验证文件位于 `output/quant-live-auth-proof.json`、`output/quant-live-startstop-proof.json`、`output/quant-live-http-proof.json` 和 `output/playwright/quant-live-connected-*`，不包含 API 凭据。

## 官方依据

- [REST 认证和签名](https://www.okx.com/docs-v5/en/#overview-rest-authentication)
- [官方模拟交易请求头与密钥创建](https://www.okx.com/docs-v5/en/#overview-demo-trading-services)
- [下单、合约张数、单向持仓与 reduceOnly](https://www.okx.com/docs-v5/en/#order-book-trading-trade-post-place-order)
- [公共合约规格](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-instruments)
- [账户余额](https://www.okx.com/docs-v5/en/#trading-account-rest-api-get-balance)
- [公共未平仓合约量及字段单位](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-open-interest)

上述链接说明交易所接口规则；生命周期、持久化和页面行为依据本项目实现。
