# CoinScope V12 16B 前端发布手册

本发布只替换 `frontend` 容器，保留 `backend`、`quant`、MySQL、ClickHouse、研究服务和所有交易状态。通用包校验、清单、镜像、隔离项目、锁、审计与回退规则沿用同包的详细发布规范；本页补充 16B 特有边界。

## 16B 变更

- 工作台、收益与交易成本页面通过类型化 REST 客户端读取，保留 Cookie、`X-Session-Account`、CSRF、401/403 处理；环境显式映射 `/api/quant/live` 或 `/api/quant/real`。
- 环境或登录账号变化时取消旧请求，并用请求序号和账号复核拒绝迟到响应；访客只允许共享模拟盘。
- 新增可附加 `X-Session-Account` 的 fetch SSE 客户端，支持补读、指数退避、超时、单订阅共享、重复事件去重和只读状态轮询降级。
- `/api/quant/research/jobs` 及其子路由在 Vite 与生产代理中优先指向主 Java 服务；其他研究、行情、自选路由继续指向原 `VITE_RESEARCH_API_PROXY_TARGET`。
- 20C 才接入真实研究任务 API。本项 SSE 证据来自隔离测试流；不能把隔离流验证写成真实任务联调。

## 发布前置

1. 目标 Java 必须具备 15–16 的六个收益与交易成本 GET 接口和完整对账字段；否则先发布 Java 前置版本。
2. 20C 接入前，`/api/quant/research/jobs` 仅要求路由到主 Java 服务，不要求当前版本已实现研究任务接口。部署人员不得用本包声称 20C 已完成。
3. 隔离验证需同时准备主 Java 目标和原研究目标两个替身，确认 jobs 路径只到主 Java，普通研究路径仍到原研究服务。
4. 只有执行过隔离 `check → plan → apply → verify → rollback → 再 apply → verify` 且有实际前端镜像 ID/摘要及非前端容器不变证据，才可标为“可部署”。

## 验证

```sh
cd frontend
npm ci
npm run typecheck
npm test
npm run build
npm run test:browser
```

预期：类型检查通过；单元测试覆盖乱序响应、账号退出、访客无实盘、重复挂载单订阅、重复事件、断线补读、退避、轮询降级、写超时零重放；代理测试证明 SSE 首事件在流结束前逐块到达。浏览器回归沿用 16A 的隔离收益页检查。

## 发布与回退

使用同包的可执行脚本和样例配置：

```sh
sh release.sh check    --config /path/to/release.env
sh release.sh plan     --config /path/to/release.env
sh release.sh apply    --config /path/to/release.env
sh release.sh verify   --config /path/to/release.env
sh release.sh rollback --config /path/to/release.env
```

`apply` 只允许更新 `frontend`，不得重启交易核心或数据库。失败时先停止后续切换、保留现场，再用旧前端镜像回退并重新验证 `/income`、静态资源和环境隔离。没有 Docker、有效镜像或隔离证据时，候选包保持不可部署状态。
