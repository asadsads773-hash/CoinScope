package com.stockvision.paper;

import static com.stockvision.paper.PaperModels.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** vn.py order/cancel concepts adapted for virtual spot trading; upstream is MIT licensed. */
@RestController
@RequestMapping("/api/paper-trading")
public class PaperTradingController {
    private final PaperTradingService service;
    public PaperTradingController(PaperTradingService service) { this.service = service; }
    @GetMapping("/state")
    public State state(@RequestHeader("X-Paper-Account") String accountId) { return service.state(accountId); }
    @PostMapping("/orders")
    public OrderData order(@RequestHeader("X-Paper-Account") String accountId, @RequestBody OrderRequest request) {
        return service.place(accountId, request);
    }
    @PostMapping("/orders/{orderId}/cancel")
    public OrderData cancel(@RequestHeader("X-Paper-Account") String accountId, @PathVariable String orderId) {
        return service.cancel(accountId, orderId);
    }
    @ExceptionHandler(MissingRequestHeaderException.class)
    ProblemDetail missingAccount(MissingRequestHeaderException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "缺少 X-Paper-Account 模拟账户 UUID。");
    }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformedOrder(HttpMessageNotReadableException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "下单参数格式无效；direction 使用 LONG/SHORT，type 使用 MARKET/LIMIT，金额和数量使用数字。");
    }
}
