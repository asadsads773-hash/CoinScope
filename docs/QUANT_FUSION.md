# 量化研究融合

候选策略页读取 CoinScope 的当前模板和自选永续合约。选择品种、周期、策略、参数与成本后，`POST /api/quant/candidates/run` 从项目历史库与行情接口取得同一批已收盘 K 线，再调用现有 vn.py CTA 量化服务。报告含输入的 SHA-256、引擎版本、两种做市撮合路径、分段收益、成本、完整平仓数与回撤。模拟盘和实盘策略实例可以用保存的参数与单位张数打开候选页，复测结果可以把策略参数带回交易表单。

候选策略页的「BTC 4 小时突破事件」调用 `GET /api/quant/breakout-events/btc-4h?bars=1200`。登录后可读取，`bars` 支持 100 至 1200。后端从项目历史库取已收盘 4 小时 K 线，缺失时由项目行情接口补齐。识别事件后只读取各事件所需的 15 分钟回踩窗口。响应含扫描范围、两个周期的收盘截止时间、事件列表和分方向统计。同一 15 分钟收盘区间、同一扫描范围可复用上次成功计算。结果用于观察信号，策略复测和下单仍走各自入口。

| 项目 | 当前集成 |
| --- | --- |
| [ABu 突破因子](https://github.com/bbfamily/abu/blob/8a48f0c583737f2ce54f1130bb68616b1699b29c/abupy/FactorBuyBu/ABuFactorBuyBreak.py) | 在 CoinScope 重新实现以收盘价区间确认入场的因子，并独立测试多空方向。 |
| [Qbot](https://github.com/UFund-Me/Qbot/tree/f0425ae4ae8bd02b79656b8f7039f4cd6874095e) | 采用其数据、策略、回测、结果的工作流，以一个批处理命令执行固定对照实验并生成逐快照报告。 |
| [vn.py CTA](https://github.com/vnpy/vnpy_ctastrategy/tree/7a8768de9784dda35a7b261a7ade1dbfbff50919) | 使用现有固定版本执行双均线策略，通过 CoinScope 的两种 Maker 价格路径和资金费账本结算。 |
| [QuantDinger](https://github.com/OpenByteInc/QuantDinger#strategy-evolution-and-signal-only-virtual-accounts) | 采用因子检验的前段与留出段比较，在 CoinScope 计算各合约的秩相关系数和样本数。 |
| [tick-stock-panel](https://github.com/shy3130/tick-stock-panel#策略研究与盘中使用) | 采用自选筛选、复测和快照归档的工作流，将所选合约和周期带入现有 CTA 复测。 |

网页的突破实验以选中的双均线参数为对照。实验组将当前已收盘价格与此前所选根数的收盘价比较，严格越过区间才允许对应方向入场。各组用参与模板所需的最大预热根数，交易区间完全对齐。选用历史资金费时，按 OKX 实际结算费率、结算所在 K 线开盘价及该根前的持仓估算。覆盖不足时接口返回错误，可缩短样本或选择仅计交易成本。

首次发布的离线批处理使用 2026-11-28 保存的 BTC 4H 行情，对照组是双均线 20/99，突破周期是 20 根。该报告属于回顾性实验。实验模板用于研究回放。

## 复算

在已经安装 `quant/requirements.txt` 并将 `integrations/vnpy-cta/runtime` 加入 Python 模块搜索路径的环境运行。输入格式与 [候选策略基线](QUANT_ROBUSTNESS.md#验证边界与后续工作) 相同。批处理可传入多个已保存快照，按输入顺序生成独立结果。

```bash
python quant/fetch_research_snapshot.py public-btc.json
python quant/research_batch.py /tmp/fusion.json public-btc.json
```

采集命令只调用 OKX 公共接口，默认以最近已收盘的 4H 边界为截止时间，也可用 `--end` 固定一个已过去的边界。回放前校验行情、标记价、资金费覆盖，重复采集请使用新文件名。

线上使用独立研究镜像，以只读方式挂载公共输入。以下命令使用现有量化镜像构建与线上相同的研究入口。目录 `$input_dir` 应含 `btc-4h.json` 且允许容器读取，`$result_dir` 供 UID 10001 写入报告。

```bash
docker build --network none --pull=false \
  --build-arg RUNTIME_IMAGE=real-time-quotes-quant:latest \
  -f quant/research.Dockerfile -t coinscope-quant-research:local quant
docker run --rm --network none --read-only --tmpfs /tmp \
  --cap-drop ALL --security-opt no-new-privileges \
  --mount "type=bind,src=$input_dir,dst=/inputs,readonly" \
  --mount "type=bind,src=$result_dir,dst=/reports" \
  coinscope-quant-research:local /reports/fusion.json /inputs/btc-4h.json
```

## 自选因子扫描

在「候选策略」选择 1–4 个自选 USDT 永续合约、15 分钟／1 小时／4 小时周期、300–600 根 K 线和 1／3／6 根收益观察期。扫描读取同一截止时刻的连续已收盘 K 线。单个合约缺数时显示对应状态，其余合约继续计算。由研究后端处理的 `POST /api/quant/factors/scan` 沿用策略复测的登录和 CSRF 校验。请求示例为 `{"instIds":["BTC-USDT-SWAP","ETH-USDT-SWAP"],"bar":"4H","bars":300,"horizon":3}`。

价格动量是过去 20 根的对数收益，价格偏离是最近 20 个对数收盘价的 Z 分数，实现波动率是最近 20 个单根对数收益的总体标准差。跳过预热后，按时间将约 70% 的区间作为前段，30% 作为留出段。以观察期为间隔抽取样本，剔除标签终点到达或越过分界的前段样本。IC 使用因子与远期收盘到收盘对数收益的 Spearman 相关，当前分位以各合约自身前段为基准。该报告用于研究筛选，交易成本和资金费由后续 CTA 复测计入。

下载 JSON 后可用 Python 标准库读取其中的行情快照并复算，核对 `methodVersion`、`inputSha256` 和 `results`。将命令中的路径替换为实际下载文件。

```powershell
python quant/factor_scan.py .\因子扫描报告.json
```
