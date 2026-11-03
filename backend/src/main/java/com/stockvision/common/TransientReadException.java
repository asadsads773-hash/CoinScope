package com.stockvision.common;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A failed read that can be retried before any strategy engine or order mutation. */
public class TransientReadException extends ResponseStatusException {
    public TransientReadException(String message) { super(HttpStatus.SERVICE_UNAVAILABLE, message); }
}
