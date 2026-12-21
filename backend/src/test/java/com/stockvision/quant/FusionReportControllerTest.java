package com.stockvision.quant;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class FusionReportControllerTest {
    @Test
    void readsLatestPublishedVersionWithoutCaching(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("report.json");
        var mvc = MockMvcBuilders.standaloneSetup(
                new FusionReportController(file.toString(), new ObjectMapper())).build();
        mvc.perform(get("/api/quant/fusion")).andExpect(status().isAccepted());
        Files.writeString(file, "{}");
        mvc.perform(get("/api/quant/fusion")).andExpect(status().isServiceUnavailable());
        Path state = directory.resolve("worker-status.json");
        Files.writeString(state, "{\"phase\":\"RETRY\",\"plan\":\"v1\",\"error\":\"internal detail\"}");
        Files.delete(file);
        mvc.perform(get("/api/quant/fusion")).andExpect(status().isServiceUnavailable());
        Files.writeString(file, """
                {"mode":"watch","plan":"v1","to":"2026-12-12T00:00:00Z",
                 "runs":{"baseline":{"vnStress":0},"atr":{"vnStress":-2},"logistic":{"vnStress":1},"qlib":{"vnStress":0}}}
                """);
        mvc.perform(get("/api/quant/fusion")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.workerStatus.phase").value("RETRY"))
                .andExpect(jsonPath("$.workerStatus.error").doesNotExist())
                .andExpect(jsonPath("$.runs.baseline.vnStress").value(0));
        Files.writeString(state, "{\"phase\":\"READY\",\"plan\":\"v1\"}");
        mvc.perform(get("/api/quant/fusion")).andExpect(status().isOk())
                .andExpect(jsonPath("$.workerStatus.phase").value("READY"));
        Files.writeString(state, "{");
        mvc.perform(get("/api/quant/fusion")).andExpect(status().isOk())
                .andExpect(jsonPath("$.workerStatus").doesNotExist());
    }
}
