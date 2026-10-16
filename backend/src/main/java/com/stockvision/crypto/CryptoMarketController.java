package com.stockvision.crypto;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestBody;

@RestController
@RequestMapping("/api/crypto")
public class CryptoMarketController {
    private final CryptoMarketDataService marketDataService;
    private final CryptoHistoryImportService historyImportService;
    private final CryptoFundingService fundingService;
    private final CryptoTurnoverService turnoverService;

    public CryptoMarketController(CryptoMarketDataService marketDataService,
            CryptoHistoryImportService historyImportService, CryptoFundingService fundingService, CryptoTurnoverService turnoverService) {
        this.marketDataService = marketDataService;
        this.historyImportService = historyImportService;
        this.fundingService = fundingService;
        this.turnoverService = turnoverService;
    }

    @GetMapping("/{instId}/funding-rate")
    public FundingRate fundingRate(@PathVariable String instId) {
        return fundingService.getRate(instId);
    }

    @GetMapping("/{instId}/turnover")
    public CryptoTurnoverService.Turnover turnover(@PathVariable String instId) {
        return turnoverService.getTurnover(instId);
    }

    @GetMapping("/tickers")
    public List<CryptoTicker> tickers(@RequestParam(defaultValue = "BTC-USDT,ETH-USDT") String instIds) {
        return marketDataService.getTickers(instIds);
    }

    @GetMapping("/{instId}/ticker")
    public CryptoTicker ticker(@PathVariable String instId) {
        return marketDataService.getTicker(instId);
    }

    @GetMapping("/{instId}/history")
    public List<Candle> history(
            @PathVariable String instId,
            @RequestParam(defaultValue = "1M") String range,
            @RequestParam(required = false) String bar) {
        return marketDataService.getHistory(instId, range, bar);
    }

    @GetMapping("/{instId}/history/page")
    public CryptoMarketDataService.CandleHistoryPage historyPage(
            @PathVariable String instId,
            @RequestParam(defaultValue = "1M") String range,
            @RequestParam(required = false) String bar,
            @RequestParam(required = false) Long before,
            @RequestParam(required = false) Integer limit,
            @RequestParam(defaultValue = "auto") String source) {
        return marketDataService.getHistoryPage(instId, range, bar, before, limit, source);
    }

    @PostMapping("/history/import")
    public CryptoHistoryImportStatus startHistoryImport() {
        return historyImportService.start();
    }

    @PostMapping("/stream/archive")
    public Map<String, Integer> archiveStream(@RequestBody CryptoMarketDataService.StreamBatch batch) {
        return marketDataService.saveStreamData(batch);
    }

    @GetMapping("/history/import")
    public CryptoHistoryImportStatus historyImportStatus() {
        return historyImportService.getStatus();
    }
}
