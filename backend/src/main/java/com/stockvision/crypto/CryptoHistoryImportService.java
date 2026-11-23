package com.stockvision.crypto;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

@Service
public class CryptoHistoryImportService {
    private static final List<String> INSTRUMENTS = List.of("BTC-USDT", "ETH-USDT");
    private static final List<String> BARS = List.of(
            "1m", "3m", "15m", "30m", "1H", "2H", "4H",
            "6H", "12H", "1D", "2D", "3D", "1W", "1M", "3M",
            "6Hutc", "12Hutc", "1Dutc", "2Dutc", "3Dutc", "1Wutc", "1Mutc", "3Mutc");
    private static final int PAGE_SIZE = 100;
    private static final Duration REQUEST_SPACING = Duration.ofMillis(125);

    private final CryptoMarketDataService marketDataService;
    private final CryptoHistoryImportProgressRepository progressRepository;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "spot-history-import");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<CryptoHistoryImportStatus> status = new AtomicReference<>(
            new CryptoHistoryImportStatus("NOT_STARTED", "", "", 0,
                    INSTRUMENTS.size() * BARS.size(), 0, 0, "历史数据导入尚未启动"));

    public CryptoHistoryImportService(CryptoMarketDataService marketDataService,
            CryptoHistoryImportProgressRepository progressRepository) {
        this.marketDataService = marketDataService;
        this.progressRepository = progressRepository;
    }

    public synchronized CryptoHistoryImportStatus start() {
        if (running.get()) return status.get();

        long existingPages = 0;
        long existingCandles = 0;
        int completedBars = 0;
        for (CryptoHistoryImportProgress progress : progressRepository.findAll()) {
            existingPages += progress.getPagesImported();
            existingCandles += progress.getCandlesImported();
            if (BARS.contains(progress.getBar()) && progress.isComplete()) completedBars++;
        }
        running.set(true);
        status.set(new CryptoHistoryImportStatus("RUNNING", "", "", completedBars,
                INSTRUMENTS.size() * BARS.size(), existingPages, existingCandles, "正在准备历史数据导入"));
        executor.submit(this::runImport);
        return status.get();
    }

    public CryptoHistoryImportStatus getStatus() {
        CryptoHistoryImportStatus current = status.get();
        if (running.get() || !"NOT_STARTED".equals(current.state())) return current;

        List<CryptoHistoryImportProgress> savedProgress = progressRepository.findAll();
        if (savedProgress.isEmpty()) return current;

        long pages = 0;
        long candles = 0;
        int completedBars = 0;
        for (CryptoHistoryImportProgress progress : savedProgress) {
            pages += progress.getPagesImported();
            candles += progress.getCandlesImported();
            if (BARS.contains(progress.getBar()) && progress.isComplete()) completedBars++;
        }
        boolean complete = completedBars == INSTRUMENTS.size() * BARS.size();
        return new CryptoHistoryImportStatus(complete ? "COMPLETED" : "PAUSED", "", "", completedBars,
                INSTRUMENTS.size() * BARS.size(), pages, candles,
                complete ? "BTC 和 ETH 历史 K 线导入完成" : "导入已暂停，重新启动后会从数据库断点继续");
    }

    private void runImport() {
        long pages = status.get().importedPages();
        long candles = status.get().importedCandles();
        int completedBars = status.get().completedBars();
        String currentInstId = "";
        String currentBar = "";
        try {
            for (String instId : INSTRUMENTS) {
                for (String bar : BARS) {
                    currentInstId = instId;
                    currentBar = bar;
                    CryptoHistoryImportProgress progress = progressRepository
                            .findById(instId + "|" + bar)
                            .orElseGet(() -> new CryptoHistoryImportProgress(instId, bar));
                    if (progress.isComplete()) continue;

                    String cursor = progress.getNextAfter();
                    boolean hasMore = true;
                    while (hasMore) {
                        Thread.sleep(REQUEST_SPACING.toMillis());
                        CryptoMarketDataService.HistoryImportPage page = fetchWithRetry(instId, bar, cursor);
                        if (page.candles().isEmpty()) {
                            progress.markComplete();
                            progressRepository.save(progress);
                            completedBars++;
                            break;
                        }
                        if (page.nextAfter() == null || page.nextAfter().equals(cursor)) {
                            throw new IllegalStateException("分页时间戳未前进：" + instId + " " + bar);
                        }

                        cursor = page.nextAfter();
                        hasMore = page.hasMore();
                        progress.advance(cursor, page.candles().size(), !hasMore);
                        progressRepository.save(progress);
                        pages++;
                        candles += page.candles().size();
                        if (!hasMore) completedBars++;
                        status.set(new CryptoHistoryImportStatus("RUNNING", instId, bar, completedBars,
                                INSTRUMENTS.size() * BARS.size(), pages, candles,
                                "已保存 " + candles + " 根 K 线"));
                    }
                    if (status.get().state().equals("RUNNING")) {
                        status.set(new CryptoHistoryImportStatus("RUNNING", instId, bar, completedBars,
                                INSTRUMENTS.size() * BARS.size(), pages, candles,
                                "已完成 " + completedBars + " / " + (INSTRUMENTS.size() * BARS.size()) + " 个周期"));
                    }
                }
            }
            status.set(new CryptoHistoryImportStatus("COMPLETED", "", "", completedBars,
                    INSTRUMENTS.size() * BARS.size(), pages, candles, "BTC 和 ETH 历史 K 线导入完成"));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            status.set(new CryptoHistoryImportStatus("INTERRUPTED", currentInstId, currentBar, completedBars,
                    INSTRUMENTS.size() * BARS.size(), pages, candles, "导入已中断，可重新启动并从断点续传"));
        } catch (Exception exception) {
            status.set(new CryptoHistoryImportStatus("FAILED", currentInstId, currentBar, completedBars,
                    INSTRUMENTS.size() * BARS.size(), pages, candles,
                    exception.getMessage() == null ? "导入失败，可重新启动并从断点续传" : exception.getMessage()));
        } finally {
            running.set(false);
        }
    }

    private CryptoMarketDataService.HistoryImportPage fetchWithRetry(String instId, String bar, String cursor)
            throws InterruptedException {
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                return marketDataService.importHistoryPage(instId, bar, cursor, PAGE_SIZE);
            } catch (RuntimeException exception) {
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
}
