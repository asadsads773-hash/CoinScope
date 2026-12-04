package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/quant")
public class QuantRobustnessController {
    private final QuantRobustnessService service;

    public QuantRobustnessController(QuantRobustnessService service) { this.service = service; }

    @PostMapping("/robustness")
    public JsonNode robustness(@RequestBody JsonNode input) { return service.evaluate(input); }

    @PostMapping("/candidates/run")
    public JsonNode candidates(@RequestBody JsonNode input) { return service.compare(input); }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformedRequest(HttpMessageNotReadableException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "稳健性验证请求 JSON 格式无效。");
    }
}
