# V12 第 17 项 · 权益曲线发布模板

本目录是第 17 项的发布模板，包含 Compose 覆盖、配置样例、增量迁移、清单模板、发布手册和 fail-closed `release.sh`。

发布模板本身不是已签发的可部署版本。只有在 `manifest.json` 补齐真实镜像 ID、平台镜像摘要或离线归档、隔离部署/回退/再升级证据，并把 `verification.*` 与 `status` 更新为可核验结果后，才能标记为 `DEPLOYABLE`。

三个开关默认全部关闭：

- `COINSCOPE_EQUITY_SAMPLING_ENABLED`：模拟盘只读采样。
- `COINSCOPE_EQUITY_REAL_SAMPLING_ENABLED`：实盘独立授权采样。
- `COINSCOPE_EQUITY_READ_ENABLED`：收益页历史读取。

回退时关闭三个开关并恢复上一版本 backend/frontend 镜像，保留 `quant_equity_snapshot` 表和既有七天收益页面。
