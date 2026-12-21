# 账号密码登录与 Cookie 会话

CoinScope 仅提供本站账号密码登录，账号由管理员通过环境变量配置；没有公开注册、第三方授权或短信登录。

## 首次配置与启动

在项目根目录创建或编辑不提交 Git 的 `.env`：

```dotenv
AUTH_BOOTSTRAP_USERNAME=admin
AUTH_BOOTSTRAP_PASSWORD=替换为自己生成的强密码
AUTH_GUEST_PASSWORD=
AUTH_COOKIE_SECURE=false
```

账号使用 3–64 位小写字母、数字、`_`、`.`、`-`，以小写字母或数字开头。密码至少 12 个字符，UTF-8 编码不超过 72 字节。

同时按 `.env.example` 配置数据库密码，然后启动：

```powershell
docker compose up --build -d
```

打开 `http://localhost:5173`，输入配置的账号和密码。前端不会读取 `.env` 中的密码，密码只传给后端。首次启动未填写 `AUTH_BOOTSTRAP_PASSWORD` 时，登录页会提示管理员完成配置，不会启用默认密码；填写了密码但账号或密码格式不合法时，后端会报配置错误。后端连接认证数据库后自动创建用户、会话表。

初始账号在数据库中保存稳定的账户 UUID 和 BCrypt 密码哈希。保留 `.env` 中的配置可在服务重建时复用同一账号；修改同名账号的密码并重新创建后端会更新密码哈希，并撤销该账号的旧会话。更换用户名会创建另一个账号，原账号不会自动删除。

支持共享模拟盘的发布版可通过 `AUTH_GUEST_PASSWORD` 启用 `guest`。重新创建后端后，访客可以查看行情、K 线、市场资讯、市场研究和默认自选，也可以启动和停止共享的 OKX 模拟盘策略、确认空仓、回测和进行稳健性验证。实盘页面和接口仅向主账号开放。清空访客密码并重新创建后端会停用访客并撤销其会话。

```powershell
# 编辑 .env 中的密码后，重新创建后端；仅 restart 不会加载新的容器环境变量。
docker compose up -d --force-recreate backend
```

## 会话行为

- 浏览器使用 `COINSCOPE_SESSION` Cookie 维持会话，属性为 `HttpOnly`、`SameSite=Lax`、`Path=/`，不设置持久化过期时间。
- 刷新页面、同一浏览器新开标签页仍保持登录；服务端默认闲置 30 分钟后失效。浏览器的“恢复上次会话”可能恢复会话 Cookie，需要明确退出时使用页面的“退出登录”。
- Cookie 中只有会话标识。用户信息和会话状态存于服务端 MySQL；前端仅在内存中保存当前用户和 CSRF 令牌，不在 localStorage 保存登录凭证或密码。
- 所有业务 `/api/**` 接口要求登录。写请求（包括登录和退出）要求 CSRF 令牌；未登录或会话失效时回到登录页，并保留站内返回路径。
- 交易及自选账户由服务端登录身份确定，客户端自填 `X-Paper-Account` 或旧匿名 Cookie 不能切换到其他账户。
- 主账号与访客共用一组 OKX 模拟盘凭据和同一个模拟盘策略账本。访客可以操作主账号的模拟盘实例。保留在数据库里的其他旧账号使用原有权限。未配置主账号时，模拟盘操作权限关闭。
- `/api/auth/session` 的 `canTradeDemo` 表示模拟盘操作权限，`canTrade` 表示主账号的实盘权限。访客在自选等普通页面仍为只读（`readOnly`）。服务端随请求校验权限和会话身份。
- 自选浏览器缓存按登录账户分区。旧访客数据库中的自选、模拟账本及量化实例保留在原账户下，不自动按客户端 UUID 认领；登录功能不会自动停止或认领原访客实例。

HTTPS 部署时设置 `AUTH_COOKIE_SECURE=true` 并重新创建所有后端。浏览器和 API 使用同一站点，通过现有 `/api` 代理访问；本地 HTTP 开发保持 `false`。

## 独立研究后端

`compose.market-research.yaml` 保留独立的研究业务数据库；认证用户和 Spring Session JDBC 会话共用主 MySQL 的认证库。主后端和研究后端必须使用相同的认证数据库、Cookie 配置及后端版本，才能复用一个浏览器会话。

```dotenv
# 可选：使用单独的共享认证库。未设置时，Compose 默认使用主后端 MySQL 数据库。
AUTH_DATASOURCE_URL=jdbc:mysql://mysql:3306/stockvision?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC
AUTH_DATASOURCE_USERNAME=stockvision
AUTH_DATASOURCE_PASSWORD=填写该库的数据库密码
```

认证库必须事先存在，数据库账号需要创建认证表及读写会话的权限。独立研究后端通过 Compose 的 `default` 网络访问主 MySQL，不会把研究行情写到交易业务库。

```powershell
docker compose -f compose.yaml -f compose.market-research.yaml up --build -d
```

上述 `--build` 会同时从当前源码重建主后端和研究后端；单独复制旧研究镜像不会包含登录模块。`AUTH_BOOTSTRAP_*` 或 `AUTH_GUEST_PASSWORD` 变化时应同时重新创建两个后端，避免旧配置覆盖密码。

## 接口

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| `GET` | `/api/auth/session` | 获取 `user`（未登录为 `null`）、`csrfToken`、`configured`、`loginRetryAfterSeconds`（未锁定为 0）和 `loginUnlockAt`；禁止缓存 |
| `POST` | `/api/auth/login` | JSON `{ "username": "...", "password": "..." }`，携带 `X-CSRF-TOKEN`；成功更新会话并返回当前用户和新令牌 |
| `POST` | `/api/auth/logout` | 携带 `X-CSRF-TOKEN`，销毁会话并返回 `204` |
| `GET` | `/actuator/health` | 无需登录的服务健康检查 |

集成客户端先读取 session 接口，再将 Cookie 和响应中的 CSRF 令牌一起用于登录；之后使用登录响应中的新令牌发送写请求。不要自动重放下单、启动策略等写请求。

### 登录限流与解锁时间

后端按可信入口识别的来源 IP 限制登录。自该来源本轮首次尝试起 15 分钟内，登录失败 5 次会暂停后续尝试；第 5 次失败及暂停期间返回 `Retry-After`。登录页刷新后可通过会话接口重读后端解锁状态，显示北京时间和倒计时，并在到期后允许手动登录，不自动重试。

生产 Nginx 的入口请求速率限制与密码错误计数独立。已有 `coinscope_login` 限流区（`8r/m`）的 HTTPS 部署，把 [日志格式](../scripts/nginx/coinscope-login-http.conf) 放入 `http` 层（例如 `/etc/nginx/conf.d/coinscope-login-http.conf`），用 [登录入口片段](../scripts/nginx/coinscope-login-server.inc) 替换 HTTPS 虚拟主机原有的精确登录 location，并保留现有 `coinscope-api.inc`。部署前执行 `nginx -t`。专用访问日志只写时间、来源 IP、状态及限流层，不记录账号、请求内容、查询参数或 Cookie。入口限流提示至少等 8 秒再试；同一出口仍有其他请求时可能再次限流。

## 交易接口鉴权

| 接口 | 登录及账户边界 | 额外要求 |
| --- | --- | --- |
| `GET /api/paper-trading/state` | 当前会话账户的本地模拟账本 | 客户端账户头不能切换身份 |
| `POST /api/paper-trading/orders` | 当前会话账户下单 | 当前会话 CSRF |
| `POST /api/paper-trading/orders/{orderId}/cancel` | 只能撤销当前账户订单，其他账户返回 404 | 当前会话 CSRF |
| `GET /api/jin10/news`、`GET /api/jin10/news/stream` | 已登录账号可读取快讯快照和事件流，含访客 | 同源会话 Cookie |
| `GET /api/quant/live/state`、`GET /api/quant/live/watchlist`、`GET /api/quant/live/leverage/{instId}` | 共享模拟盘及主账号的策略选品 | 模拟盘操作权限 |
| `POST /api/quant/live/sessions`、`POST /api/quant/live/sessions/{sessionId}/stop`、`POST /api/quant/live/reconciliation/{instId}/confirm-flat` | 主账号和访客操作同一套模拟盘实例账本 | 模拟盘操作权限及当前会话 CSRF |
| `GET /api/quant/real/account`、`GET /api/quant/real/state` 及实盘策略写接口 | 独立实盘，只向主账号开放 | 实盘权限，写请求要求当前会话 CSRF |
| `GET /api/quant/live/instruments/{instId}` | 所有已登录账号均可读取公开合约规格 | 不读取交易账户或启动策略 |
| `/api/quant/templates`、`/research`、`/backtests`、`/robustness` | 所有账号均须登录 | POST 研究／回测请求也要求当前会话 CSRF |

Python quant HTTP 是后台内部执行协议，不接收浏览器账号密码或交易所密钥；标准 Compose 仅绑定宿主机 `127.0.0.1:8091`，研究实例没有发布端口，浏览器只访问受保护的 Java API。不要将内部端口直接开放给公网。

参考了 [JustAuth](https://github.com/qzw1210/JustAuth) 的认证模块分工，以及 [NJUlogin](https://github.com/Do1e/NJUlogin) 的账号密码和 Cookie 会话使用思路。本站无需接入第三方 OAuth 或校园统一认证，没有引入这两个仓库作为运行依赖。

## 本地验证记录（2026-10-25）

- 后端全量 Maven 打包及回归：622 项通过；认证集成测试覆盖共享认证库与业务库分离、密码变更事务回滚及并发登录限流。
- 前端 Node 回归：218 项通过，Vite 生产构建通过。
- 隔离 MySQL 8.4、两个独立业务库、两个实际 Java API 实例：18 项 HTTP 检查通过，包含 Cookie 属性、登录会话轮换、CSRF 轮换与跨后端写请求、账户伪造防护、旧页面账号不匹配拦截、共享退出失效。
- Playwright 浏览器：密码错误提示、登录返回原页面、刷新保持登录、手机退出后重新访问受保护地址被拦截；桌面与 390px 手机布局检查通过。

以上为本地隔离环境验证；线上部署需另行执行并核验。

### 仅转发 SSH 和前端的部署

FRP 两端仅保留 22222 → 22 和 5173 → 5173，服务端代理端口绑定 127.0.0.1。HTTPS 入口的登录、普通 API、网页及行情 WebSocket 都转发至 127.0.0.1:5173。前端通过 Docker 内部地址 http://backend:8080 请求后端。后端 8080 保留在内网主机回环地址，供本机检查使用。

只有在前端端口仅发布到回环地址、Nginx 覆盖 Host、X-Forwarded-For 和 X-Forwarded-Proto 的部署中，才设置前端环境变量 COINSCOPE_TRUSTED_PROXY 为实际 Docker 网关地址、COINSCOPE_PUBLIC_HOST 为 HTTPS 主机名。网桥变化后重新核对。公网直连前端的部署应留空这两项。
