package com.stockvision.research;

/** The request may or may not have reached the research service; recovery must use the idempotency key. */
public class ResearchApiTimeoutException extends RuntimeException {
    public ResearchApiTimeoutException(String message, Throwable cause) { super(message, cause); }
}
