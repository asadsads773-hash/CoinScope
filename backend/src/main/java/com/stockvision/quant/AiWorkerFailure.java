package com.stockvision.quant;

import org.springframework.http.HttpStatus;

class AiWorkerFailure extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final boolean ambiguousOutcome;
    private final boolean cacheFallbackAllowed;

    AiWorkerFailure(HttpStatus status, String code, String detail,
                    boolean ambiguousOutcome, boolean cacheFallbackAllowed) {
        super(detail);
        this.status = status;
        this.code = code;
        this.ambiguousOutcome = ambiguousOutcome;
        this.cacheFallbackAllowed = cacheFallbackAllowed;
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    boolean ambiguousOutcome() {
        return ambiguousOutcome;
    }

    boolean cacheFallbackAllowed() {
        return cacheFallbackAllowed;
    }
}
