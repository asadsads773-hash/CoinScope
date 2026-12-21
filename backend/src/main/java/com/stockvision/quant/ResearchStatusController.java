package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.auth.TradingAuthorization;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class ResearchStatusController {
    private final TradingAuthorization authorization;
    private final ObjectMapper mapper;
    private final SystemHealthService health;

    public ResearchStatusController(TradingAuthorization authorization, ObjectMapper mapper,
            SystemHealthService health) {
        this.authorization = authorization;
        this.mapper = mapper;
        this.health = health;
    }

    @GetMapping("/api/system/health")
    public ResponseEntity<ObjectNode> health(Authentication authentication) {
        if (!authorization.canTrade(authentication)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var runtime = Runtime.getRuntime();
        var jvm = ManagementFactory.getRuntimeMXBean();
        var disk = Path.of(".").toFile();
        ObjectNode result = health.snapshot();
        result.put("at", result.path("sampledAt").asLong(System.currentTimeMillis()))
                .put("started", jvm.getStartTime()).put("uptime", jvm.getUptime())
                .put("heapUsed",runtime.totalMemory()-runtime.freeMemory()).put("heapMax",runtime.maxMemory())
                .put("diskAvailable",disk.getUsableSpace()).put("diskTotal",disk.getTotalSpace());
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            double load = os.getProcessCpuLoad();
            if (load >= 0) result.put("cpu",load);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping({"/api/quant/research/accounts", "/api/quant/research/unified"})
    public ResponseEntity<Void> retiredAccounts(Authentication authentication) {
        if (!authorization.canTrade(authentication)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return ResponseEntity.status(HttpStatus.GONE).cacheControl(CacheControl.noStore()).build();
    }
}
