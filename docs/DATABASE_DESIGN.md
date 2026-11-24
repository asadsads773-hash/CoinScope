# 面向数万个品种的 K 线存储

更新时间：2026-10-08。用户选择 MySQL + ClickHouse 分层存储。本文区分本机已实现结构与未来生产集群。

本次400,972根已有数据的迁移与运行结果见 [迁移记录](STORAGE_MIGRATION_2026-10-08.md)。

## 1. 规模与存储边界

按 **30,000 个品种、24 小时连续交易**估算。下表是原始容量估算场景，不是当前采集配置；系统不再采集 1 分钟 K 线。股票实际交易日和交易时间不同，不应按此数字直接采购硬件。

| 保存粒度 | 每日行数 | 每年行数 |
| --- | ---: | ---: |
| 仅 1 分钟 | 43,200,000 | 15,768,000,000 |
| 1m + 15m + 1H + 4H | 46,980,000 | 17,147,700,000 |

MySQL 默认保留最近 **2 天**的 K 线；未收盘记录不会因超龄被清理。仅分钟数据两天约 8,640 万行。若每行加索引占 250–500 字节，约 21.6–43.2 GB；这是容量假设，不是本项目测量结果，也不包括副本、备份、日志、队列积压和预留空间。

ClickHouse 保存长期历史，不设置自动过期。月、周、日与更小周期按相同字段保存。历史导入也走相同归档流程，不能长期挤占 MySQL 热层。

5 次/秒是页面刷新上限。30,000 品种逐帧写库会达到每秒 150,000 次更新；采集器需要按品种、周期、开盘时间合并当前桶，批量写入。当前归档只发送未知状态旧历史或已收盘 K 线，不将每次未收盘变化都写进 ClickHouse。

## 2. 已实现数据流

```mermaid
flowchart LR
    P[REST / 页面转发的正式 K线] --> A[Spring Boot]
    A -->|事务内同时写入| H[(MySQL market_candle_hot)]
    A -->|已收盘 / 旧历史| Q[(MySQL market_candle_outbox)]
    Q --> W[批量归档 Worker]
    W --> C[(ClickHouse market_candle_history)]
    C -->|核对字段和版本| W
    W -->|确认同版本已保存后清理超龄行| H
    R[统一历史查询] --> H
    R -->|时间游标 / FINAL 去重| C
    R --> U[现有前端 API]
    M[(MySQL 品种 / 周期 / 游标 / 最新报价 / 费率)] --- A
```

现货与永续用不同 `instrument_id`。不同资产可以在同一事实表中保存，查询以数值品种编号和周期编号过滤；不用为每个品种建立一张表或一个 API。

前端 API 与 Candle DTO 保持兼容。`source=database` 表示只读本地两层数据库；`api / database / mixed` 仍表示上游与本地来源，不表示 MySQL 和 ClickHouse 的占比。外部历史补采任务继续由用户手动启动。

## 3. MySQL 表

建表源：[mysql.sql](../backend/src/main/resources/storage/mysql.sql)。这是后端启动时执行的受管结构；`__PARTITIONS__` 由 Java 按 UTC 日期填充，不能把模板直接粘贴到 MySQL 执行。

| 表 | 主键 / 关键约束 | 用途 |
| --- | --- | --- |
| `market_instrument` | `instrument_id BIGINT UNSIGNED`；唯一 `venue + external_code` | 全局品种身份、市场类型、基础币、计价币、固定 `shard_id` |
| `market_interval` | `interval_id SMALLINT`；二进制唯一 `code` | 24 个非 1s 周期、固定时长或月历周期、时区边界 |
| `market_candle_hot` | `(instrument_id, interval_id, price_basis, open_time)` | 近期可更新 K 线，按开盘 UTC 毫秒时间每天分区 |
| `market_candle_outbox` | 相同 K 线键；`queued_at` 索引 | 已提交但尚未确认归档的完整数据；同一键合并到最新版本 |
| `market_storage_sequence` | 每个 MySQL 分片一个持久计数器 | 按批分配版本号，重启与热层清理后不重置 |
| `market_storage_migration` | 迁移名称 | 迁移条数与完成时间，避免每次启动重复复制 |
| `crypto_ticker_latest` | 当前品种代码 | 最新报价，暂时沿用现有实现 |
| `crypto_funding_observation` | 当前品种 / 观察时间 | 已观察的预估费率，暂时沿用现有实现 |
| `crypto_history_import_progress` | 当前品种 / 周期 | BTC/ETH 外部历史导入断点，原样保留 |
| `crypto_candle_history` | 原有字符串键 | 迁移前旧表，停止作为默认写入入口，保留用于核对与恢复 |

### 行情字段

- `open_time BIGINT`：开盘 UTC 毫秒。结束时间按交易所周期、交易日历和时区推导，不固定把月线当 30 天。
- OHLC、`volume`、`quote_volume` 均为 `DECIMAL(36,18)`；缺失量额为 NULL。
- `state`：0 未知，1 未收盘，2 已收盘。旧数据 NULL 确认状态迁移为 0。
- `price_basis`：0 上游原样价格。未来接股票复权时扩展不同口径编号，不能覆盖同一条原始序列。
- `source`：0 旧表迁移，1 REST，2 浏览器转发 WebSocket。浏览器输入来源不能当作交易所身份认证。
- `received_at`：后端观察时间，迁移旧历史为 NULL；不能用迁移时间假装原始观察时间。
- `version`：同键每次接受修改后的递增版本；与冷热两层合并及归档确认有关。

`1m` 是分钟，`1M` 是月；旧表默认不区分大小写，存在混淆风险。新周期字典使用 `ascii_bin` 并转成数字主键。UTC 与 UTC+8 日线、周线、月线使用不同编号，不拼接。

### 分区管理

初始化创建旧历史承接分区、近期每日分区、未来 14 天分区及兜底 `p_future`。后台每小时将 `p_future` 拆出新日期分区。超龄数据逐行核对后清理，当前保留空的过期分区与旧表备份。

两天是热层的逻辑保留窗口。MySQL DELETE 释放可复用页，但分区文件不会自动缩小；当前保留空分区，所以长期生产磁盘预算必须配合受控分区回收。

生产分区释放必须先建立分片写入屏障，暂停相关历史补写，然后确认分区为空再 DROP。单独“查空后删除分区”存在补写竞争，不能自动启用。扩展集群时需要增加受控分区回收任务，避免长期积累空分区；当前没有此写入屏障。

MySQL 要求分区字段出现在每个唯一键中，所以联合主键包含 `open_time`。分区事实表不建外键，关系由采集服务及离线完整性审计维护。[MySQL 唯一键限制](https://dev.mysql.com/doc/refman/8.4/en/partitioning-limitations-partitioning-keys-unique-keys.html)、[InnoDB 分区限制](https://dev.mysql.com/doc/refman/8.4/en/partitioning-limitations-storage-engines.html)。

## 4. ClickHouse 表与查询

建表源：[clickhouse.sql](../backend/src/main/resources/storage/clickhouse.sql)。

```sql
ENGINE = ReplacingMergeTree(version)
PARTITION BY toYYYYMM(fromUnixTimestamp64Milli(open_time, 'UTC'))
ORDER BY (instrument_id, interval_id, price_basis, open_time)
```

月份分区用于生命周期管理，排序键用于单品种单周期按时间读取。时间及价格保持原始精度，价格和量额使用 ZSTD 压缩。HTTP JSON 回读使用 BigDecimal 解析数字，避免先转换成 double 导致量额精度丢失。没有为数万个品种建立数万个分区。[ClickHouse 分区设计](https://clickhouse.com/docs/concepts/best-practices/partitioning-keys)、[排序键设计](https://clickhouse.com/docs/concepts/best-practices/choosing-a-primary-key)。

`ReplacingMergeTree` 的后台合并具有延迟，不是唯一约束。重试可能产生相同键的重复物理行；业务查询与归档核对使用 **FINAL**，选择最新版本。统计、训练与量额汇总也必须读取去重后的数据，不能直接对原始重复行求和。[官方版本去重语义](https://clickhouse.com/docs/reference/engines/table-engines/mergetree-family/replacingmergetree)。

历史分页不使用大 OFFSET：固定 `instrument_id + interval_id + price_basis`，再传 `open_time < before`、倒序 LIMIT。API 每页上限 300；永续近 24 小时成交额使用连续 96 根已收盘的 15 分钟 K 线。MySQL 和 ClickHouse 同时有某根 K 线时，按 `version` 选择新版本。

近期 MySQL 已能提供整页时，ClickHouse 只查该页最早时间之后的数据以缩小范围。ClickHouse 不可用时完整热层页可以继续返回；需要冷层填补的页面返回明确错误，避免把临时故障误报成没有历史。

## 5. 写入、重试和清理

1. 品种注册独立提交后缓存编号。K 线按时间排序获取行锁，以最新已保存状态判断更新是否可接受。
2. 未收盘记录不能覆盖已收盘记录；普通推送按累计量防止倒退。已收盘 REST 可以修正最终量额；最终 REST 记录不再被浏览器 WebSocket 覆盖。
3. 同批分配持久版本，更新热层，并将未知／已收盘行放入 outbox；事务失败一起回滚。相同数据不会因为页面不断读取而反复产生新版本。
4. Worker 每秒调度，默认一批 1,000 行，最高可配置 5,000，本机迁移积压使用 5,000；这是调度与批量配置，不是已测得吞吐。HTTP 插入后从 ClickHouse 回读核对完整字段与版本。
5. 核对成功后，只删除 outbox 中仍是该版本的行；只清理超出热层天数、仍是该版本且不是未收盘状态的热层行。较新的写入不会被旧确认删除。
6. 归档后仍留在热层的近期行，过期时再次进入核对流程。延迟历史重新入库时先恢复冷层基准，避免因热层清空而重置状态或版本。
7. ClickHouse 失败保留 outbox，以2秒起逐步退避到60秒自动重试。数据库或整个采集系统永久故障仍需备份恢复，outbox 本身不是灾难备份。

目前队列、热层和版本计数器位于同一个 MySQL 实例。未来分片后，每个分片拥有自己的这些表和 Worker；一个品种必须始终由固定分片负责写入版本。

## 6. 原有数据迁移与恢复

首次启用新模式时：

1. 切换前停止旧后端写入；从旧表注册品种，按二进制周期编号复制全部记录。
2. 事务内核对总行数、主键映射和 OHLC、量额、确认状态；不匹配则回滚迁移，新服务拒绝完成启动。
3. 迁移标记完成后，后台将旧历史归档；读取接口已可使用热层，逐步切换到冷层。
4. 原 `crypto_candle_history` 和导入游标保留。历史外部补采仍为 PAUSED，与向 ClickHouse 搬运已有本地数据是两个任务。

状态接口：`GET /api/crypto/storage/status`。人工迁移核对可用 `?exactCounts=true`；精确全表计数在大库会较慢，不应每秒轮询。

发生服务问题时先停归档／写入并保留卷，通过 MySQL 备份、旧表与 ClickHouse 核对后恢复。`MARKET_STORAGE_ENABLED=false` 可读取旧模式，但旧表不会接收新模式写入；**直接切换会看不到迁移后新增的数据**。正式回退需先把热层与冷层最新去重数据逆向同步到旧表并核对，不能把开关当作无损回退。

停止服务使用 `docker compose down`；不要删除 `mysql-data`、`clickhouse-data`、导入进度或版本计数器。

## 7. 未来数万个品种的生产部署

当前落地是一套本机 MySQL + 单节点 ClickHouse。它提供存储接口和正确的数据生命周期，**没有通过亿级数据容量或并发压测**。扩展之前仍需要实测吞吐、压缩率、查询延迟和故障恢复。

推荐的生产拓扑：

```mermaid
flowchart TD
    CAT[全局品种目录 / 固定分片映射]
    COL[后端全天采集器 / 限流 / 缺口任务] --> ROUTE[按 instrument_id 路由]
    CAT --> ROUTE
    ROUTE --> M1[(MySQL 分片 1: 热层 / outbox / revision)]
    ROUTE --> MN[(MySQL 分片 N: 热层 / outbox / revision)]
    M1 --> W1[归档 Worker 1]
    MN --> WN[归档 Worker N]
    W1 --> C[ClickHouse 分片集群 / 每片副本]
    WN --> C
    C --> D[Distributed 历史查询]
    D --> P[特征 / 数据快照 / 预测 Worker]
```

- MySQL 不按品种建表，按固定映射路由到分片，再按日分区。当前 `shard_id` 已有字段，但多分片路由尚未实现。
- 品种只能在全局目录注册，再把同一数值编号复制到各分片；不能让不同分片独立自增生成彼此冲突的编号。当前注册器只接 OKX，新增交易所需要带 venue 的数据适配器。
- 扩容时显式迁移分片归属并暂停相关品种写入。不要改变 `hash % 分片数` 后静默重映射；必须同时保留版本连续性。
- ClickHouse 生产使用 Keeper、`ReplicatedReplacingMergeTree` 与 `Distributed`，至少按故障恢复目标配置副本及备份；当前没有自动创建集群。
- 后端采集器需要独立于浏览器全天运行、按交易所限制分组订阅、批量写入与持久缺口补采。当前仍只在页面活动时接收实时数据。
- 不能靠全量订阅后每秒调用几万个 REST 请求解决采集。持久数据采集与前端价格刷新分别配置。
- 监控队列最老等待时间、积压行数、磁盘余量、采集延迟、缺口与归档错误；空间不足要暂停新历史补采，不能跳过核对删除旧数据。
- 费率观察长期积累、逐笔成交、订单簿和完整 ticker 历史应另建事实表并进入冷层；目前这些没有做长期分区归档。

## 8. 预测模块的数据接口

训练读 ClickHouse 最新去重记录，固定品种、周期、价格口径、UTC 起止与数据截止时间。只接受 `state=2`；未知旧历史和未收盘数据须补齐或排除。

建议 MySQL 管理任务、模型版本、数据集快照清单和最新预测；ClickHouse 管理特征及长期预测结果。不要往 K 线表添加每个模型的特征列或预测价格。

尚未创建的表：`dataset_snapshot`、`model_run`、`prediction_job`、`prediction_latest`；长期结果键建议为 `(instrument_id, interval_id, price_basis, model_version, as_of, target_time)`。

当前 ReplacingMergeTree 保留最新修正版，不能重建“当时看到的每个历史版本”；outbox 也会合并待写版本。严格可重复训练与回测必须保存不可变数据快照及校验清单；如果要求按历史观察时点回放，还需另建只追加的修订事件表。资金费率按预测前已知的观察时间匹配，不能使用后来才知道的结算值。

推荐先完成后端持续采集与数据完整性报告，再接入预测 Worker。此次提供存储基础，没有启动训练或恢复全量上游导入。
