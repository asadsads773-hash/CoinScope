package com.stockvision.research;

public class ResearchApiUnavailableException extends RuntimeException {
    public ResearchApiUnavailableException(String message) { super(message); }
    public ResearchApiUnavailableException(String message, Throwable cause) { super(message, cause); }
}
