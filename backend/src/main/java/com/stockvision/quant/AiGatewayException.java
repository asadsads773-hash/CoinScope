package com.stockvision.quant;

import org.springframework.http.HttpStatus;

class AiGatewayException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final String requestId;
    private final String callStatus;
    private final boolean retryable;

    AiGatewayException(HttpStatus status, String code, String detail, String requestId,
                       String callStatus, boolean retryable) {
        super(detail);
        this.status = status;
        this.code = code;
        this.requestId = requestId;
        this.callStatus = callStatus;
        this.retryable = retryable;
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    String requestId() {
        return requestId;
    }

    String callStatus() {
        return callStatus;
    }

    boolean retryable() {
        return retryable;
    }
}
