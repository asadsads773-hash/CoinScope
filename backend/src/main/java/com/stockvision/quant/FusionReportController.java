package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class FusionReportController {
    private static final Set<String> PHASES = Set.of("REFRESHING", "RETRY", "READY");
    private static final List<String> CASES = List.of("baseline", "atr", "logistic", "qlib");
    private final Path report;
    private final ObjectMapper mapper;

    public FusionReportController(@Value("${FUSION_REPORT_PATH:}") String path, ObjectMapper mapper) {
        this.report = path.isBlank() ? null : Path.of(path);
        this.mapper = mapper;
    }

    @GetMapping("/api/quant/fusion")
    public ResponseEntity<JsonNode> latest() {
        if (report == null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        try (var stream = Files.newInputStream(report)) {
            var data = mapper.readTree(stream);
            if (!(data instanceof ObjectNode result) || !data.path("to").isTextual()
                    || CASES.stream().anyMatch(key -> !data.path("runs").path(key).path("vnStress").isNumber())) {
                throw new IOException("Incomplete fusion report");
            }
            Instant.parse(data.get("to").asText());
            if ("watch".equals(data.path("mode").asText())) {
                ObjectNode state = workerStatus();
                if (state != null && state.path("plan").equals(data.path("plan"))) {
                    result.set("workerStatus", state);
                }
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
        } catch (NoSuchFileException missing) {
            ObjectNode state = workerStatus();
            if (state != null && "RETRY".equals(state.path("phase").asText())) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "研究进程未能发布首份融合实验报告。");
            }
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).build();
        } catch (IOException | DateTimeParseException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "融合实验报告暂不可用。");
        }
    }

    private ObjectNode workerStatus() {
        try (var stream = Files.newInputStream(report.resolveSibling("worker-status.json"))) {
            var status = mapper.readTree(stream);
            if (!(status instanceof ObjectNode state) || !PHASES.contains(state.path("phase").asText())) return null;
            return state.retain("plan", "phase", "lastAttemptAt", "nextRetryAt");
        } catch (IOException ignored) {
            // Offline reports and older workers have no separate scheduler status.
            return null;
        }
    }
}
