# BTC 4 小时前向观察与成交账本

`btc-4h-sma-20-99-protected-v1` 从北京时间 2026-11-26 20:00 起观察 BTC-USDT-SWAP。首根可观察的 4 小时 K 线于北京时间 11-27 00:00 收盘。预热只用更早的已收盘行情。策略参数、保护参数和复核门槛随版本冻结。前向样本达到 90 天且两种撮合路径都完成至少 20 笔平仓后进入复核，继续检查净收益、回撤和退出记录。

## 模拟执行

- 双均线信号使用 20/99。按每笔 3 USDT 的计划风险与 100 USDT 的开仓名义金额上限计算张数，并向下对齐合约步长。持仓期间拦截新增开仓。价格变动会改变持仓的盯市名义金额。
- 入场均价反向移动 3%，或策略的 Maker 平仓委托一根 4 小时 K 线仍未完成时，撤销原委托并进入模拟保护退出。保护模式只处理剩余仓位。容量不足时等待后续可成交路径点，保护退出完成前拦截开仓。
- 模拟权益从高点回撤 20 USDT 时停止开仓，尝试退出剩余仓位。跳空、成交不足和费用都可能让实际回撤超过触发线。
- 两条 K 线内价格路径各运行一遍。普通成交按挂单价计算，保护退出估算 10 个基点的不利成交偏差。每笔另计 7 个基点的假设成交费。每根 K 线使用同一个成交量预算。盘口队列、交易所延迟、真实 IOC 确认和强平需要在 OKX 模拟盘单独验证。

## 快照与回放

在项目根目录用当前公共行情代理采集。`--previous` 可复用此前快照并补齐缺口，连续确认的行情和已匹配结算记入快照。接近 API 资金费历史留存边界时应保留快照链，覆盖不足以 `INCOMPLETE_FUNDING` 标记并隐藏汇总净收益。BTC 采用 UTC 0、8、16 点检查应有的结算记录，以对应标记价 K 线开盘价估算资金费。回放拒绝缺失、重复或未确认的 K 线。

```powershell
New-Item -ItemType Directory -Path output/btc-forward-20261126 -Force | Out-Null
python quant/btc_forward.py fetch --proxy http://127.0.0.1:7897 |
  Set-Content -Encoding utf8 output/btc-forward-20261126/snapshot.json
$quantRoot = (Get-Location).Path
docker run --rm --network none `
  --mount "type=bind,source=$quantRoot/quant,target=/workspace/quant,readonly" `
  --mount "type=bind,source=$quantRoot/output/btc-forward-20261126,target=/audit,readonly" `
  -w /workspace/quant -e PYTHONPATH=/opt/upstream:/workspace/quant `
  --entrypoint python real-time-quotes-quant:latest -m btc_forward report /audit/snapshot.json
```

后续采集带上 `--previous output/btc-forward-20261126/snapshot.json`，先写入新文件。确认回放成功并保存报告后，可将新快照作为下一次的 `--previous`。报告含输入、计划和执行代码的 SHA-256。快照采集仅调用公开行情接口，回放容器关闭网络。

## 独立观察服务

`compose.btc-observer.yaml` 使用独立的 Compose 项目和持久卷。`quant/Dockerfile.observer` 基于已审核的量化镜像构建，使用市场研究网络中的公开行情代理。服务以非 root 账号运行，启动命令只进入 `btc_observer`。服务未配置账户凭证，也不对外暴露端口。

```bash
docker build --pull=false --network none -f quant/Dockerfile.observer \
  --build-arg OBSERVER_BASE=real-time-quotes-quant:final-20261126 \
  -t coinscope-btc-observer:20261127 quant
docker compose -f compose.btc-observer.yaml up -d --no-deps --no-build --pull never
docker compose -f compose.btc-observer.yaml logs --tail 10 observer
docker compose -f compose.btc-observer.yaml exec -T observer cat /observe/collector-status.json
```

服务启动即采集，后续在每根 4 小时 K 线收盘三分钟后运行。行情读取或回放失败时保留上一份有效数据并退避重试。资金费尚未补齐时每五分钟重试，报告显示缺失记录数。`/observe/observation.json` 原子保存快照和对应回放，服务重启时从该文件续接。健康检查会标记过期快照。达到原计划约 3000 根 K 线的计算上限后，服务保留既有证据并报告错误，需在原快照归档后切换到下一观察版本。

## OKX 实际成交对账

使用 `python quant/trade_ledger.py export.json` 读取本地导出。准备同一账户、同一子账户和同一净仓模式下，从已确认空仓开始的 BTC-USDT-SWAP 完整成交及资金费账单。`fills` 对应 OKX 成交明细，`fundingBills` 对应账户资金费支出或收入记录。JSON 还需 `instId`、`fromMillis`、`toMillis`（不含）、`openingContracts`（零）、`endingContracts`（空单为负值）、`contractValue`、`fillsComplete`、`fundingComplete`。可传入 `markPrice` 和以 `clOrdId` 索引的 `signalPriceByClientOrder`。

账本按成交重建仓位，检查末仓张数，按成交或账单 ID 等幂去重并拒绝冲突记录。报告分列成交产生的已实现盈亏、带符号手续费、资金费和末仓浮动盈亏。成交偏差以该笔实际成交价格和已保存的信号参考价格计算。偏差已反映在成交盈亏里，汇总时仅作诊断。缺信号参考价则本笔偏差为空，缺完整资金费则净收益为空。账本报告中的已实现净收益包括窗口内已记账的手续费和资金费。该口径应与交易所账单及相同窗末时刻核对。 [OKX 成交与账单接口](https://www.okx.com/docs-v5/en/)
