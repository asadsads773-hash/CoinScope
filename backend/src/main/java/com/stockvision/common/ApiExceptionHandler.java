package com.stockvision.common;

import java.time.Instant;

import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
@Order(-1)
public class ApiExceptionHandler {
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    ProblemDetail handleMissingEndpoint() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "请求的接口或资源不存在。");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail handleResponseStatus(ResponseStatusException exception) {
        HttpStatusCode status = exception.getStatusCode();
        var problem = ProblemDetail.forStatusAndDetail(status, exception.getReason());
        problem.setTitle(status.toString());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }
}
