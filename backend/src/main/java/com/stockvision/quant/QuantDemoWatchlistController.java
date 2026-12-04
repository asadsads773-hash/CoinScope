package com.stockvision.quant;

import com.stockvision.crypto.WatchlistRegistry;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuantDemoWatchlistController {
    private final WatchlistRegistry watchlist;

    public QuantDemoWatchlistController(WatchlistRegistry watchlist) {
        this.watchlist = watchlist;
    }

    @GetMapping("/api/quant/live/watchlist")
    public List<String> instruments(@RequestHeader("X-Paper-Account") String accountId) {
        return watchlist.instrumentIds(accountId);
    }
}
