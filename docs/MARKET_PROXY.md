# 公共行情代理部署

`compose.proxy.yaml` 为后端公共 OKX REST 请求和 Vite 的公共 WebSocket 转发提供独立 HTTP CONNECT 代理。代理参数默认留空；普通 Compose 启动仍可直连。公共代理设置不会自动作用于私有交易请求，也不改动数据库、量化服务或启动历史导入。

代理使用用户指定的第三方封装镜像 `daitcl/mihomo:v1.19.32`，固定摘要 `sha256:135c5a84aaecea1c119ca842ace4425906ff328f737a0ce256fd8e8bc0adfe4c`，该构建支持 `linux/amd64`。镜像包含 Mihomo v1.19.32 与 Metacubexd v1.273.1。容器不发布宿主机端口，连接 Compose 的 `default` 与 `market-research` 网络；应用通过 `http://market-proxy:7890` 访问。无需 host 网络、TUN、特权模式或 Docker socket。主配置只读挂载，节点缓存保存在专用持久卷。缓存也含节点凭据，应按私有数据管理。

本项目显式设置入口，以受限代理模式启动镜像中的 Mihomo 核心；镜像自带的配置生成脚本与 Caddy 面板保持关闭，同时禁用原本探测 Caddy `8080` 的镜像健康检查。原核心文件带 `cap_net_bind_service` 文件 capability，直接在 `cap_drop: ALL` 下执行会被 Linux 拒绝。入口用普通 `cp` 将核心复制到限额 128 MiB、`exec,nosuid,nodev` 的私有 tmpfs，随后执行无文件 capability 的副本，保留只读根文件系统及全部 capability 移除设置。

## 生成私有配置

以下命令用于 Linux 上已有运行部署的项目目录，需要 Bash、Python 3.9+、Docker Compose。以下按 rootful Docker、root 用户部署编写：代理默认使用 UID 0 且移除所有 capabilities，权限 `0600` 的配置也必须由 UID 0 拥有。输出目录必须在仓库外；已有目录必须属于当前用户且权限为 `0700`。不要启用 shell tracing，也不要把订阅放入命令行、`.env`、工单或 Git。

```bash
set +x
umask 077
market_proxy_dir="${XDG_CONFIG_HOME:-$HOME/.config}/coinscope/market-proxy"
install -d -m 700 "$market_proxy_dir"
IFS= read -r -s -p '订阅地址（输入隐藏）: ' market_subscription
printf '\n'
printf '%s\n' "$market_subscription" > "$market_proxy_dir/subscription.input"
unset market_subscription

python3 scripts/setup-market-proxy.py \
  --subscription-file "$market_proxy_dir/subscription.input" \
  --output-dir "$market_proxy_dir" \
  && rm -- "$market_proxy_dir/subscription.input"

export MARKET_PROXY_CONFIG="$market_proxy_dir/config.yaml"
export OKX_HTTP_PROXY=http://market-proxy:7890
export OKX_WS_HTTP_PROXY=http://market-proxy:7890
```

仅在生成成功后删除输入文件。需要保留订阅副本时，为脚本增加 `--copy-subscription`，它会额外生成权限 `0600` 的 `subscription.url`。重新运行脚本会原子替换配置并生成新的 controller secret；随后重新创建代理容器，使只读文件挂载指向新配置：

```bash
docker compose -f compose.yaml -f compose.proxy.yaml \
  up -d --no-deps --force-recreate market-proxy
```

脚本仅使用 Python 标准库，读取已有订阅文件并校验 HTTPS、主机名、端口及禁止 userinfo。脚本不请求网络，不执行或转换订阅内容，不显示订阅地址或底层异常。生成文件以 JSON 编码保存为 `config.yaml`，JSON 是 mihomo 可读取的 YAML 子集。Linux 上配置和可选副本均为 `0600`，新目录为 `0700`；Windows 的 `chmod` 不能替代 NTFS ACL，正式配置应在 Linux 生成。

主配置由本地可信模板产生：

- 订阅 URL 仅进入 `proxy-providers.subscription.url`，每小时刷新，缓存不覆盖主配置，下载上限 5 MiB，User-Agent 为 `clash.meta`。
- provider 与 fallback 组每 5 分钟通过 `https://openapi.okx.com/api/v5/public/time` 检查节点，超时 5 秒，期望 HTTP `200`；provider 单独开启检查。
- fallback 选择首个可用节点。仅 `okx.com` 及其子域可通过，其他代理目的地 `REJECT`。新增研究来源时需人工审查后在可信模板中逐项增加域名规则。
- controller 只监听容器内 `127.0.0.1:9090`，每次生成随机 secret；无公网管理面板。mixed port 只供 Docker 网络内的应用使用。
- `log-level: silent` 且 Docker 日志驱动为 `none`，避免订阅错误信息携带 URL；通过业务探针检查状态，不打印配置或原始订阅响应。

provider 原生接受 `proxies:` YAML、逐行节点 URI、base64 URI 列表，无需向第三方转换站提交订阅。完整 Clash YAML 作为 provider 输入时只解析节点列表；不要把远程完整配置作为主配置或合并其规则、controller、TUN、UI 等字段。节点缓存仍受订阅提供者控制，仅使用自己信任的订阅。

## 更新现有服务

保持现有 `.env` 的数据库配置及 Compose 项目名称。将以下四项添加或更新到项目 `.env`，其中配置路径替换为上面 `MARKET_PROXY_CONFIG` 的实际绝对路径。这里仅保存文件路径与容器网络地址，不写入订阅或 controller secret。Linux 的 `COMPOSE_FILE` 用冒号分隔；保存后，日常 `docker compose up`、`restart`、`config --quiet` 会继续使用代理 overlay，避免下一次启动恢复直连。

```dotenv
COMPOSE_FILE=compose.yaml:compose.proxy.yaml
MARKET_PROXY_CONFIG=/absolute/private/directory/config.yaml
OKX_HTTP_PROXY=http://market-proxy:7890
OKX_WS_HTTP_PROXY=http://market-proxy:7890
```

若还需接入无法直连的 OKX 模拟盘，单独显式配置 `OKX_DEMO_HTTP_PROXY=http://market-proxy:7890`，随后重新创建后端。留空仍为私有请求直连；它不继承公共 `OKX_HTTP_PROXY` 或系统代理，也不会自动换区域域名。模拟盘请求继续通过官方 HTTPS 校验证书、禁止跟随重定向，并固定 `x-simulated-trading: 1`。不要关闭证书校验或把 API 凭据写进代理地址。该操作不下单、不调整账户模式或恢复策略。模拟盘私有状态及启停接口另要求服务器配置的操作账号权限，详见 [登录与交易鉴权](LOGIN.md)。

先确认生成成功、配置文件存在，再执行下面的现有服务更新步骤。基础前后端由 proxy overlay 固定使用代理；此组合无需开启研究预览。

```bash
market_compose() {
  docker compose -f compose.yaml -f compose.proxy.yaml "$@"
}

market_compose config --quiet
market_compose build backend frontend

market_compose up -d --no-deps market-proxy
market_compose up -d --no-deps backend frontend
```

主前端在镜像构建时完成 `npm ci` 和生产构建，运行时不再挂载源码或依赖卷；无需额外执行临时容器 `npm ci`，旧卷保留。`--no-deps` 适用于数据库与量化服务已在运行的现有部署，只重新创建指定服务。首次部署应先按主 README 完成原有依赖启动。

如果原来还运行研究预览，它仍使用独立的开发配置和依赖卷，主前端已不再共用该卷。已启用独立研究服务的部署可采用下列可选组合；基础部署跳过这一节。研究后端镜像使用 `strategy-candidate` 标签，需要包含当前后端代码。两个研究服务从 `.env` 的 `OKX_HTTP_PROXY`、`OKX_WS_HTTP_PROXY` 透传代理，代理同时连接研究网络。

```bash
research_compose() {
  docker compose -f compose.yaml -f compose.market-research.yaml \
    -f compose.proxy.yaml --profile research-preview "$@"
}

research_compose config --quiet
docker build -f backend/Dockerfile -t real-time-quotes-backend:strategy-candidate .
research_compose up -d --no-deps market-research-backend market-research-preview
```

长期使用研究组合时，`COMPOSE_FILE` 可改为 `compose.yaml:compose.market-research.yaml:compose.proxy.yaml`，并按原部署方式保留预览 profile。部署工具也可从仓库外的私有环境文件导出这些变量。不要把 `config` 的展开结果当作诊断日志；使用 `config --quiet`。不要执行删除卷的命令，以保留行情、导入断点和节点缓存。

## 验证与排查

```bash
market_compose ps market-proxy backend frontend
# 从应用网络验证 CONNECT 与 OKX 公共响应，不依赖后端镜像安装 curl。
market_compose exec -T frontend node --input-type=module -e '
import https from "node:https";
import { HttpsProxyAgent } from "https-proxy-agent";
const request = https.get("https://openapi.okx.com/api/v5/public/time", {
  agent: new HttpsProxyAgent("http://market-proxy:7890")
}, response => {
  console.log("OKX HTTP", response.statusCode);
  response.resume();
  process.exitCode = response.statusCode === 200 ? 0 : 1;
});
request.setTimeout(15000, () => request.destroy());
request.on("error", () => { console.error("OKX proxy request failed"); process.exitCode = 1; });
'
curl --fail --silent --show-error --max-time 15 http://127.0.0.1:8080/actuator/health
curl --fail --silent --show-error --max-time 15 http://127.0.0.1:5173/ -o /dev/null
```

还应在浏览器确认行情报价与 K 线持续更新、公共 WSS 握手为 `101` 且收到订阅数据。代理进程启动不代表订阅和节点就绪；下载失败或节点不可用时，业务请求仍可能失败。HTTP 健康检查只能验证该端点可达，不能代替 WSS 验证。切换节点不会迁移已有 TCP 连接，WSS 需要客户端重连。

镜像来源：[用户指定的 Docker Hub 仓库](https://hub.docker.com/r/daitcl/mihomo)、[镜像构建文件](https://github.com/daitcl/mihomo/blob/main/Dockerfile)、[镜像默认入口](https://github.com/daitcl/mihomo/blob/main/docker-entrypoint.sh)。核心与配置来源：[Mihomo 固定稳定版](https://github.com/MetaCubeX/mihomo/releases/tag/v1.19.32)、[订阅配置](https://wiki.metacubex.one/en/config/proxy-providers/)、[订阅格式](https://wiki.metacubex.one/en/config/proxy-providers/content/)、[fallback](https://wiki.metacubex.one/en/config/proxy-groups/fallback/)、[controller](https://wiki.metacubex.one/en/config/general/)。
