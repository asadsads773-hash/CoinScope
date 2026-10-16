# 历史图表右拖修复（2026-10-09）

已修复并更新 localhost:5173 / localhost:8080 的运行服务。旧页面可 Ctrl+F5 刷新一次。

## 原因与修改

- 快速鼠标移动从已加载区域跨过左边界时，旧处理函数只接受拖动前已经在边界的情况，导致越界距离丢失。`MarketChart.vue` / `chartHistory.js` 现在按蜡烛数量保留越界部分，分页后消费距离并保持原缩放；新手势可重试失败页。
- 后端超过近期约1440根时强制只读本地数据库，把缓存终点当历史终点。`CryptoMarketDataService.java` 现在按需使用历史接口，每次最多100根补足图表页；近期接口边界也会继续历史接口。仅真正耗尽且本地无更早记录才结束，临时失败返回可重试错误。`source=database` 仍只查数据库，批量导入未恢复。参数遵循 [OKX 官方历史K线接口](https://www.okx.com/docs-v5/en/#order-book-trading-market-data-get-candlesticks-history)。
- 宿主/容器图表文件hash相同且含新代码，但新导航仍取到旧处理函数，确认Vite转换缓存未失效。`compose.yaml` 为Docker前端设置文件轮询，`vite.config.js` 400ms检测挂载文件变化；重建并更新服务后已验证实际新函数生效。行情刷新周期没有变化。
- 截图“开盘698”是ECharts插入的类别序号；tooltip现在从原始蜡烛读取OHLC，最高/最低也不再错位。

## 验证

- 后端 `mvn -q -f backend/pom.xml package`：76项通过，包含原14个日历范围用例和12个新增历史分页/异常用例。
- 前端 `node --test frontend/tests/*.test.mjs`、容器 `npm test`：各25项通过；容器 `npm run build`通过。
- 真实鼠标、HTTP夹具：快速单段跨边界进入更早时间且跨度不变；模拟502后下一次拖动重试成功；真实滚轮达到最大缩放后分页仍保持span=2。
- 真实上游与真实鼠标：BTC日线由近1年视图连续右拖10次，共3286根，到2017-10-10T16:00:00Z（北京时间2017-10-11），hasMore=false。再次拖动不新增数据；恢复视图回到近1年。未通过内部方法设置测试缩放位置。
- 真实更早接口：4H旧边界2026-02-10之前读到300根（2025-12-22T16:00:00Z起），hasMore=true/source=api；1H超过65天也读到300根且可继续。
- 真实悬停tooltip四项价格与原始蜡烛一致，类别序号不再进入价格。
- 后端health=UP，frontend/MySQL/ClickHouse健康；导入仍PAUSED，3699页/369900根。

证据在 `output/playwright/`：`drag-boundary-results.txt`、`drag-max-zoom-results.txt`、`drag-live-endpoint-results.json`、`history-beyond-recent-results.json`、`chart-tooltip-results.txt`；截图为 `drag-live-endpoint-fixed.png` / `chart-tooltip-fixed.png`。夹具中的502与主动中断会产生预期浏览器网络错误，不代表生产运行失败。

前一次审计的“1444根4H起点”仅验证了旧近期缓存边界，不能代表行情源完整历史；本次修复解除该限制。各品种/周期实际起点取决于行情源可用数据，不承诺等同BTC日线日期。
