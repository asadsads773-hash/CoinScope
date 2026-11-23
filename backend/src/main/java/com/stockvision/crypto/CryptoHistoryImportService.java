package com.stockvision.crypto;

import com.stockvision.storage.MarketHistoryLifecycle;
import com.stockvision.storage.MarketHistoryLifecycle.Phase;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

@Service
public class CryptoHistoryImportService {
    private static final List<String> INSTRUMENTS = List.of("BTC-USDT", "ETH-USDT");
    private static final List<String> BARS = List.of(
            "1m", "3m", "15m", "30m", "1H", "2H", "4H",
            "6H", "12H", "1D", "2D", "3D", "1W", "1M", "3M",
            "6Hutc", "12Hutc", "1Dutc", "2Dutc", "3Dutc", "1Wutc", "1Mutc", "3Mutc");
    private static final int PAGE_SIZE = 100;
    private static final int TOTAL_BARS = INSTRUMENTS.size() * BARS.size();
    private static final Duration REQUEST_SPACING = Duration.ofMillis(125);

    private final CryptoMarketDataService marketDataService;
    private final CryptoHistoryImportProgressRepository progressRepository;
    private final CryptoCandleHistoryWriter writer;
    private final MarketHistoryLifecycle lifecycle;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "spot-history-import");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<RunStatus> status = new AtomicReference<>(
            new RunStatus("NOT_STARTED", "", "", "历史数据导入尚未启动"));

    public CryptoHistoryImportService(CryptoMarketDataService marketDataService,
            CryptoHistoryImportProgressRepository progressRepository, CryptoCandleHistoryWriter writer,
            MarketHistoryLifecycle lifecycle) {
        this.marketDataService = marketDataService;
        this.progressRepository = progressRepository;
        this.writer = writer;
        this.lifecycle = lifecycle;
    }

    public synchronized CryptoHistoryImportStatus start() {
        if (running.get()) return getStatus();

        // One explicitly started run never crosses a delete/re-add boundary, even if it has not
        // reached the affected instrument yet. A subsequent explicit run can use the new generation.
        Map<String, Long> generations = new LinkedHashMap<>();
        for (String id : INSTRUMENTS) {
            Long generation = lifecycle.withLock(id, () -> lifecycle.phase(id) == Phase.ACTIVE
                    ? lifecycle.generation(id) : null);
            if (generation != null) generations.put(id, generation);
        }
        if (generations.isEmpty()) {
            status.set(new RunStatus("PARTIAL", "", "", "BTC 和 ETH 均已移除，未启动导入。"));
            return getStatus();
        }
        var preparing = new RunStatus("RUNNING", "", "", "正在准备历史数据导入");
        var response = render(preparing, coverage());
        running.set(true);
        status.set(preparing);
        try {
            executor.submit(() -> runImport(generations));
        } catch (RuntimeException ex) {
            running.set(false);
            status.set(new RunStatus("FAILED", "", "", "无法启动历史数据导入。"));
            throw ex;
        }
        return response;
    }

    public CryptoHistoryImportStatus getStatus() {
        return render(status.get(), coverage());
    }

    private Coverage coverage() {
        long pages = 0, candles = 0;
        int completed = 0, saved = 0, unavailable = 0;
        for (String id : INSTRUMENTS) {
            List<CryptoHistoryImportProgress> progress = lifecycle.withLock(id, () -> lifecycle.phase(id) == Phase.ACTIVE
                    ? progressRepository.findAllByInstId(id) : null);
            if (progress == null) { unavailable++; continue; }
            for (var item : progress) {
                if (!BARS.contains(item.getBar())) continue;
                saved++;
                pages += item.getPagesImported();
                candles += item.getCandlesImported();
                if (item.isComplete()) completed++;
            }
        }
        return new Coverage(completed, saved, unavailable, pages, candles);
    }

    private static CryptoHistoryImportStatus render(RunStatus run, Coverage coverage) {
        String state = run.state(), message = run.message();
        if ("NOT_STARTED".equals(state) && coverage.saved() > 0) {
            boolean complete = coverage.completed() == TOTAL_BARS;
            state = complete ? "COMPLETED" : "PAUSED";
            message = complete ? "BTC 和 ETH 历史 K 线导入完成" : "导入已暂停，重新启动后会从数据库断点继续。";
        } else if ("COMPLETED".equals(state) && coverage.completed() < TOTAL_BARS) {
            state = "PARTIAL";
            message = "部分历史覆盖已移除，未达到完整导入。";
        }
        if (coverage.unavailable() > 0 && !"PARTIAL".equals(state))
            message += " 已移除或正在清理的品种不计入已完成覆盖。";
        return new CryptoHistoryImportStatus(state, run.instId(), run.bar(), coverage.completed(), TOTAL_BARS,
                coverage.pages(), coverage.candles(), message);
    }

    private void runImport(Map<String, Long> generations) {
        String currentInstId = "";
        String currentBar = "";
        boolean skipped = generations.size() != INSTRUMENTS.size();
        try {
            instruments: for (var target : generations.entrySet()) {
                String instId = target.getKey();
                long generation = target.getValue();
                for (String bar : BARS) {
                    currentInstId = instId;
                    currentBar = bar;
                    var progress = lifecycle.withLock(instId, () -> current(instId, generation)
                            ? progressRepository.findById(instId + "|" + bar)
                                .orElseGet(() -> new CryptoHistoryImportProgress(instId, bar)) : null);
                    if (progress == null) { skipped = true; continue instruments; }
                    if (progress.isComplete()) continue;
                    status.set(new RunStatus("RUNNING", instId, bar, "正在导入当前周期历史 K 线。"));
                    String cursor = progress.getNextAfter();
                    while (true) {
                        Thread.sleep(REQUEST_SPACING.toMillis());
                        var page = fetchWithRetry(instId, bar, cursor, generation);
                        if (page == null || !commitPage(progress, generation, cursor, page)) {
                            skipped = true;
                            continue instruments;
                        }
                        if (progress.isComplete()) break;
                        cursor = page.nextAfter();
                    }
                }
            }
            status.set(skipped ? new RunStatus("PARTIAL", "", "", "已跳过移除或重新添加的品种，未达到完整导入。")
                    : new RunStatus("COMPLETED", "", "", "BTC 和 ETH 历史 K 线导入完成"));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            status.set(new RunStatus("INTERRUPTED", currentInstId, currentBar, "导入已中断，可重新启动并从断点续传"));
        } catch (Exception exception) {
            status.set(new RunStatus("FAILED", currentInstId, currentBar,
                    exception.getMessage() == null ? "导入失败，可重新启动并从断点续传" : exception.getMessage()));
        } finally {
            running.set(false);
        }
    }

    private boolean current(String instId, long generation) {
        return lifecycle.phase(instId) == Phase.ACTIVE && lifecycle.generation(instId) == generation;
    }

    private boolean commitPage(CryptoHistoryImportProgress progress, long generation, String cursor,
            CryptoMarketDataService.HistoryImportPage page) {
        String id = progress.getInstId(), bar = progress.getBar();
        return lifecycle.withLock(id, () -> {
            if (!current(id, generation)) return false;
            if (page.candles().isEmpty()) {
                progress.markComplete();
            } else {
                if (page.nextAfter() == null || page.nextAfter().equals(cursor))
                    throw new IllegalStateException("分页时间戳未前进：" + id + " " + bar);
                writer.upsert(id, bar, page.candles());
                progress.advance(page.nextAfter(), page.candles().size(), !page.hasMore());
            }
            progressRepository.save(progress);
            return true;
        });
    }

    private CryptoMarketDataService.HistoryImportPage fetchWithRetry(String instId, String bar, String cursor, long generation)
            throws InterruptedException {
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            if (!lifecycle.withLock(instId, () -> current(instId, generation))) return null;
            try {
                return marketDataService.fetchImportPage(instId, bar, cursor, PAGE_SIZE);
            } catch (RuntimeException exception) {
                if (!lifecycle.withLock(instId, () -> current(instId, generation))) return null;
                lastError = exception;
                if (attempt < 4) Thread.sleep(1_000L * (attempt + 1));
            }
        }
        throw lastError == null ? new IllegalStateException("历史数据导入请求失败") : lastError;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    private record RunStatus(String state, String instId, String bar, String message) { }
    private record Coverage(int completed, int saved, int unavailable, long pages, long candles) { }
}
