package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/quant")
public class QuantTradingController {
    private final QuantTradingService service;
    public QuantTradingController(QuantTradingService service) { this.service = service; }

    @GetMapping("/templates")
    public JsonNode templates() { return service.templates(); }

    @PostMapping("/backtests")
    public JsonNode backtest(@RequestBody JsonNode request) { return service.backtest(request); }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformedRequest(HttpMessageNotReadableException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "回测请求 JSON 格式无效。");
    }
}
