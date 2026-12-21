# CoinScope V12 · 第 17 项 · 权益曲线发布手册

本包只覆盖第 17 项：后台只读采样器、`quant_equity_snapshot` 表、按时间范围查询接口和收益页权益曲线。
`/api/quant/live` 仍是模拟盘，`/api/quant/real` 仍是实盘，本项不新增第三个账户环境，也不恢复旧影子账户。

## 1. 边界

- 采样器只读：`account/config`、`account/balance`、`account/positions` 和账户级 USDT 划转账单。
- 采样器不下单、不撤单、不平仓、不调杠杆、不启用任何策略。
- 实盘采样由 `COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED` 单独授权，默认关闭。
- 三个开关默认全部关闭：未开启时既有七天收益页行为完全不变。

## 2. 逐项上线顺序

1. **迁移**：执行 `migrations/V12_17__quant_equity_snapshot.sql`。语句为 `CREATE TABLE IF NOT EXISTS`，只新增表，不修改既有表。
2. **采样**：设置 `COINSCOPE_EQUITY_SAMPLING_ENABLED=true`（模拟盘）。实盘需要额外单独设置 `COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED=true`。
3. **读取**：确认采样已连续写入后，再设置 `COINSCOPE_EQUITY_READ_ENABLED=true` 开放历史读取。

每一步都应先在隔离环境演练，再在目标环境按同样顺序执行。

## 2.1 发布脚本接口

发布包根目录提供 `release.sh`：

```sh
sh release.sh check
sh release.sh plan
sh release.sh apply
sh release.sh verify
sh release.sh rollback
```

- `check` 先校验 `SHA256SUMS`、迁移摘要和 manifest 结构，再要求只读交易影响证据文件（`RELEASE_PREFLIGHT_EVIDENCE_FILE`）中活动模拟盘/实盘会话、持仓、挂单和在途任务全部为 0，且 `readOnly`、`readOnlySql`、`readOnlyRequests` 均为真。
- `apply` 还要求 `manifest.status=DEPLOYABLE`、全部验证项为真、镜像 ID 与摘要/归档可核验；本候选包这些字段为 `null` 或 `false`，会直接阻断。
- `rollback` 只关闭三个权益开关并恢复上一版本 backend/frontend 镜像，不执行任何删表语句。

## 3. 隔离环境演练

```sh
export COMPOSE_PROJECT_NAME=coinscope-v12-17-isolated
docker compose -f /srv/coinscope/compose.yaml -f ./compose.release.yaml --env-file ./config.env config --format json > /tmp/v12-17-compose.json
docker compose -f /srv/coinscope/compose.yaml -f ./compose.release.yaml --env-file ./config.env up -d backend frontend
```

- 使用独立项目名、独立端口和独立数据库；不得连到业务库。
- 演练期间使用只读替身账户，禁止把真实凭证写入本包。
- 演练完成后执行第 6 节的回退步骤，确认七天页面与既有接口行为不变。

## 4. 验证清单

- [ ] `GET /api/quant/live/equity-history` 返回 `enabled`、`scope=ACCOUNT_EQUITY_HISTORY` 和 `points`。
- [ ] 未采样或未授权时返回 `enabled=false`，`points` 为空，既有 `/api/quant/live/income` 不受影响。
- [ ] 缺失时间桶返回 `recorded=false` 且金额为 `null`，页面出现断点而不是 0。
- [ ] 入金样本的 `transferAdjustedChangeSincePrevious` 不因入金增加。
- [ ] 实盘接口在未授权时按现有权限规则拒绝。
- [ ] `quant_equity_snapshot` 中同一 `(environment, account_id, bucket_start_ms)` 只有一行。

## 5. 上线后观察

- 采样表行数应随 `COINSCOPE_EQUITY_SAMPLE_DELAY_MS` 稳定增长；连续两次观察之间缺失即为采样缺口。
- `reason_code` 出现 `ACCOUNT_DISCONNECTED`、`EQUITY_UNAVAILABLE`、`MARGIN_UNAVAILABLE` 或 `FLOW_*` 时，权益曲线相应位置必须显示不可用，不得补零。
- 关闭采样开关后，表内已写入记录保留。

## 6. 回退

1. 将 `COINSCOPE_EQUITY_SAMPLING_ENABLED`、`COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED`、`COINSCOPE_EQUITY_READ_ENABLED` 全部设为 `false` 并重启 backend。
2. 恢复上一版本 backend 与 frontend 镜像。
3. 保留 `quant_equity_snapshot` 表与已采样记录，不执行 `DROP TABLE`。
4. 确认 `/api/quant/live/income`、`/api/quant/real/income` 与七天收益页恢复原状。
5. 回退不需要回滚交易服务逻辑；本项未改动下单与风控路径。
