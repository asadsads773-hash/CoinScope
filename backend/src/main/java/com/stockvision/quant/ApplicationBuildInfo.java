package com.stockvision.quant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record ApplicationBuildInfo(String version, String revision, String builtAt) {
    public ApplicationBuildInfo(
            @Value("${coinscope.build.version:0.0.1-SNAPSHOT}") String version,
            @Value("${coinscope.build.revision:unknown}") String revision,
            @Value("${coinscope.build.time:unknown}") String builtAt) {
        this.version = safe(version, "0.0.1-SNAPSHOT");
        this.revision = safe(revision, "unknown");
        this.builtAt = safe(builtAt, "unknown");
    }

    private static String safe(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
