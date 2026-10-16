package com.stockvision.storage;

import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MarketStorageController {
    private final ObjectProvider<CandleArchiveWorker> worker;
    public MarketStorageController(ObjectProvider<CandleArchiveWorker> worker) { this.worker=worker; }
    @GetMapping("/api/crypto/storage/status")
    public Map<String,Object> status(@RequestParam(defaultValue="false") boolean exactCounts) {
        CandleArchiveWorker archive=worker.getIfAvailable();
        return archive==null?Map.of("mode","legacy-mysql"):archive.status(exactCounts);
    }
}
