# 原 BTC 混合预测研究模块

当前主界面已按用户要求简化为 [自选自动技术面](TECHNICAL_OUTLOOK.md)，不需要下述配置／训练步骤。`/paper-trading` 现在跳转 `/watchlist`。原研究代码、模型文件和历史结果保留；本文记录原实现与兼容 API，模型服务仅通过 `research` Compose profile 按需启动。

来源参考：[用户指定的开发方案](https://chatgpt.com/share/6acb4252-cae4-83ec-86c5-66cb7bd04882)。在现有 CoinScope 中实现，不另建一套网页或数据库。

## 使用

原 `PredictionWorkbenchView.vue` 的工作流程（当前不在路由入口）：

1. 同步 BTC 永续 `BTC-USDT-SWAP` 已收盘 `1H` K 线，默认 2,000 根，允许 600–10,000 根。
2. 配置并保存规则版本。每次保存生成独立版本，历史模型和结果继续关联原配置。
3. 选择规则并训练模型，任务完成后查看准确率、Macro-F1、训练多数类基线和混淆矩阵。
4. 选择该规则版本的模型生成最新预测，或者执行独立历史回测。
5. 在预测记录中查看生成时点、依据 K 线、预测窗口及实际后验结果。未到目标收盘时保持待验证。

界面不会预置虚构概率或盈利数据。默认门槛较严格，观望或零笔交易是正常实际结果。

## 数据与模型

Java 经 OKX 公共接口获取正式 K 线，通过现有 `CryptoCandleHistoryWriter` 写入 MySQL／ClickHouse 分层存储，再由 `CandleHistoryReader` 读取。新同步任务固定一个品种、一种周期且限制总量，与原已暂停的 BTC／ETH 现货批量导入独立。

只采用 `confirmed=true` 且已经收盘、小时对齐、OHLC／量额有效的记录。排序去重后检查连续性；存在缺口时只使用最近连续段并说明可用数量，不补造 K 线。最新预测刷新正式近期数据并核对最新收盘时点。模型不使用页面临时蜡烛、当前未收盘数据或当前 OI／资金费率冒充历史特征。

Python 使用 `HistGradientBoostingClassifier`，输入包括 1／4／12 根收益、EMA 差、RSI、MACD 柱、ATR 相对价格、24 根波动率、相对过去 24 根成交量及实体／上下影线比例。所有特征只读取当根及之前的信息。

默认标签为未来 4 根收盘收益：超过 +0.5% 为上涨，低于 −0.5% 为下跌，其余为震荡。末尾尚无未来标签的记录直接排除。按时间顺序取前 80% 的已标注样本训练，后 20% 验证；训练尾部隔离整个预测窗口，避免标签跨越测试边界。禁用模型默认随机早停验证。评估完成后才用全部已知标签重新训练供当前预测使用的模型。

模型输出是未经概率校准的分类估计。预测页面分别展示上涨／下跌／震荡估计与最终做多／做空／观望，附每条规则条件的实际值、门槛和是否通过。模型与规则版本必须完全匹配。

模型文件由服务端生成 UUID 标识，保存在 `prediction-models` 卷中；客户端不能提供模型路径。训练记录保存时间范围、样本量、特征列表和配置指纹。

## 历史回测口径

回测独立训练一个只见过过去数据的模型，仅交易样本外区间；不能拿全部历史重新拟合的最新预测模型去模拟过去。训练／测试区间和隔离数量随报告返回。

- 已收盘 K 线产生信号，下一根开盘成交；最多一笔持仓。
- 默认单笔计划风险 0.5%、止损 1.5 ATR、止盈 2R、最长持有 8 根。
- 按 BTC 等效数量计算，名义敞口不超过权益，为无杠杆研究模型。
- 进出双边手续费和滑点。跳空穿越止损按更差开盘处理；同一根同时触及止盈和止损采用止损。
- 最后持仓按最后收盘平仓，计入成本；权益曲线包含未平仓浮盈亏。
- **尚未计入永续资金费率、保证金、爆仓、盘口深度和部分成交。** 报告明确列出这些假设，不代表完整交易所合约净收益。

展示总收益、最大回撤、年化小时收益波动对应的 Sharpe、胜率、交易次数、总手续费、期末权益及持有 BTC 基准。查看权益／回撤曲线和每笔进出场、费用、盈亏、离场原因。

## 接口与持久化

浏览器 API 统一携带本地访客 `X-Paper-Account` UUID。该标识用于此本地应用的数据隔离，不是正式账户认证。公共行情共享，规则、模型、任务、预测和回测记录按访客隔离。

| 方法 | 路径 | 作用 |
| --- | --- | --- |
| GET | `/api/prediction/state` | 数据状态、默认配置、规则版本、模型、预测、最近任务和独立回测报告历史 |
| POST | `/api/prediction/strategies` | `{name,config}` 保存不可变规则版本 |
| POST | `/api/prediction/data/sync` | `{count}` 启动有界历史同步 |
| POST | `/api/prediction/models/train` | `{strategyId}` 启动模型训练 |
| POST | `/api/prediction/backtests` | `{strategyId}` 启动样本外回测 |
| GET | `/api/prediction/tasks/{id}` | 查询所属任务 |
| POST | `/api/prediction/predict` | `{strategyId,modelId}` 生成并保存最新预测 |

训练、同步、回测异步返回任务 ID，状态为 `QUEUED`、`RUNNING`、`SUCCEEDED`、`FAILED`。计算任务串行且排队有上限。服务重启会将未完成任务标记失败，用户可重新发起；已完成记录和模型文件保留。

状态分别列出最近 20 个任务和最近 20 份成功回测报告；新训练／同步任务不会挤走报告。数据窗口还返回最近连续段数量，训练与回测按该数量检查最低样本要求。

内部 Python FastAPI 端口 8000 仅在 Compose 网络中开放，提供 `/health`、`/validate`、`/train`、`/predict`、`/backtest`，不持有交易所密钥，不写任何委托。

原 `paper_account`、`paper_position`、`paper_order`、`paper_trade` 及 `/api/paper-trading/*` 保留兼容；`/quant-strategies` 的九个 vn.py 官方模拟盘策略继续独立运行。预测结果不自动触发它们。

## 构建和检查

```powershell
docker compose --profile research build ml-service
docker compose --profile research up -d ml-service
docker compose exec -T ml-service python -m unittest discover -s tests -v
```

后端运行 Maven 测试，前端运行 `npm test` 和 `npm run build`。更换后端容器前检查正在运行的官方模拟策略；其既有重启语义会停止实例并清理自身挂单。停止整个环境时保留所有持久卷。

实际功能验证及桌面／手机截图放在 `output/`，不作为业务源码。

2026-10-11 本地验收：后端 317、前端 93、模型服务 21 项测试通过，前后端构建成功。实际同步 2,000 根连续已收盘小时线，完成训练、最新预测、样本外回测、访客隔离和服务重启后模型加载；真实浏览器保存／训练／预测／回测流程、立即刷新后的模型选择及 375px 五个工作区均通过，未提交交易委托。旧模拟账本回读一致，原历史导入仍为 PAUSED。

该次真实样本模型准确率约 67.27%，训练多数类基准约 68.04%，Macro-F1 约 0.288；模型并未优于此基准。宽松规则验证回测产生 18 笔交易、净收益约 −3.86%，严格默认规则没有交易。此验收验证功能与数据口径，未证明模型具有盈利能力。记录和截图分别见 `output/reference/prediction-api-result.json`、`output/playwright/prediction-workbench-result.json` 与 `output/playwright/prediction-*.png`。

实现依据：[HGB 官方 API](https://scikit-learn.org/stable/modules/generated/sklearn.ensemble.HistGradientBoostingClassifier.html)、[时间序列划分与 gap](https://scikit-learn.org/stable/modules/generated/sklearn.model_selection.TimeSeriesSplit.html)、[FastAPI 容器部署](https://fastapi.tiangolo.com/deployment/docker/)、[OKX V5 公共行情](https://www.okx.com/docs-v5/zh/#order-book-trading-market-data-get-history-candlesticks)。
